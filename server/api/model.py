import base64
import asyncio
import json
import logging
import re
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import os
from functools import lru_cache
from pathlib import Path
import tempfile
import threading
from urllib.parse import urlsplit, urlunsplit

import httpx
from dotenv import load_dotenv
from langchain_core.messages import HumanMessage, SystemMessage
from langchain_google_genai import ChatGoogleGenerativeAI, GoogleGenerativeAIEmbeddings
from langchain_openai import ChatOpenAI, OpenAIEmbeddings
from pydantic import BaseModel, ValidationError
from config import (
    CONTEXT_WINDOW_CHARS,
    REFINE_FULL_CONTENT_LIMIT,
    ATTACHMENT_NAME_RESERVE_RATIO,
    VLM_PROVIDER,
    LLM_MODEL,
    OPENAI_COMPAT_BASE_URL,
    GOOGLE_API_KEY,
    OPENAI_API_KEY,
    EMBEDDING_PROVIDER,
    EMBEDDING_MODEL,
    VLM_MAX_OUTPUT_TOKENS,
    VLM_CONTEXT_WINDOW_TOKENS,
    VLM_TIMEOUT_SECONDS,
    LOCAL_LLM_TIMEOUT_SECONDS,
)
from api.runtime_settings import load_settings
from api.codex_oauth import codex_response
from process_lock import exclusive_file_lock, async_exclusive_file_lock
from contextlib import asynccontextmanager

load_dotenv()

_LOGGER = logging.getLogger(__name__)
_LOCAL_INFERENCE_THREAD_LOCK = threading.RLock()
_LOCAL_INFERENCE_LOCK_PATH = Path(tempfile.gettempdir()) / "knu-local-inference.lock"


@contextmanager
def local_inference_slot(provider: str | None = None):
    """Serialize local inference across worker and API processes."""
    active_provider = str(
        provider or load_settings().get("refine", {}).get("provider") or ""
    ).lower()
    if active_provider not in {"ollama", "lmstudio", "local", "mlx"}:
        yield
        return
    with _LOCAL_INFERENCE_THREAD_LOCK:
        with exclusive_file_lock(_LOCAL_INFERENCE_LOCK_PATH):
            yield


@asynccontextmanager
async def async_local_inference_slot(provider: str):
    if provider not in {"ollama","lmstudio","local"}:
        yield
        return
    async with async_exclusive_file_lock(_LOCAL_INFERENCE_LOCK_PATH):
        yield

# 임베딩 벡터 차원 수(pgvector schema와 반드시 동일해야 하며, embedding model 변경 시 함께 수정)
_embedding_dim_raw = os.getenv("EMBEDDING_DIM")
if not _embedding_dim_raw or not _embedding_dim_raw.strip().isdigit():
    raise RuntimeError(
        "EMBEDDING_DIM 환경변수가 없거나 정수가 아닙니다 "
        f"(현재 값: {_embedding_dim_raw!r}). "
        "pgvector 스키마의 벡터 차원과 동일한 정수로 .env에 설정하세요."
    )
EMBEDDING_DIM = int(_embedding_dim_raw)

def _env_int(name: str, default: int) -> int:
    raw = os.getenv(name)
    if raw is None or raw.strip() == "":
        return default
    try:
        return int(raw)
    except ValueError:
        return default


@lru_cache(maxsize=1)
def get_context_window_chars() -> int:
    """config.py compatibility wrapper."""
    return CONTEXT_WINDOW_CHARS


def get_llm_context_char_budget(
    env_name: str,
    *,
    default: int,
    min_chars: int = 1000,
) -> int:
    """RAG 입력용 문자 예산을 환경변수 기반으로 반환한다.

    실제 모델 context window(LM Studio 설정)와
    앱의 stuffing budget을 분리하기 위해 직접 문자 수를 관리한다.
    """
    return max(
        min_chars,
        _env_int(env_name, default),
    )


@lru_cache(maxsize=1)
def get_answer_context_char_budget() -> int:
    return get_llm_context_char_budget(
        "ANSWER_CONTEXT_CHAR_BUDGET",
        default=6000,
    )


def get_refine_full_content_limit() -> int:
    return REFINE_FULL_CONTENT_LIMIT


def get_attachment_name_reserve() -> int:
    override = os.getenv("ATTACHMENT_NAME_RESERVE")
    if override and override.strip():
        try:
            return max(0, int(override))
        except ValueError:
            pass
    ratio = ATTACHMENT_NAME_RESERVE_RATIO
    return max(0, int(get_answer_context_char_budget() * ratio))


@lru_cache(maxsize=2)
def _get_reranker(model_name: str, max_length: int):
    from retrieval.local_reranker import load_reranker
    return load_reranker(model_name, max_length)


def clear_reranker_cache() -> None:
    _get_reranker.cache_clear()
    from retrieval.local_reranker import release_memory
    release_memory()


# ── VLM 이미지 → 텍스트 유틸 ────────────────────────────────────
# curriculum.py 등 이미지를 VLM에 넘기는 파서들이 공통으로 사용.



def _active_vlm() -> dict:
    return load_settings()["school_chat"]


def _local_extra_body(provider: str) -> dict:
    """Return the provider-native switch that disables extraction reasoning."""
    if provider == "vllm":
        return {}
    if provider == "ollama":
        # Ollama's OpenAI-compatible endpoint maps this top-level field to
        # `think: false`. Template kwargs are not the control for this API.
        return {"reasoning_effort": "none"}
    return {"reasoning_effort": "none"}


class ImageOutputError(ValueError):
    """Image extraction failed; partial output must not be indexed."""


class ImageOutputSchemaError(ImageOutputError):
    """A complete provider response did not match its output contract."""


class ImageOutputTruncated(ImageOutputError):
    """The model hit its output cap rather than completing its response."""


class ImageAnalysisTimeout(ImageOutputError):
    """The image request exceeded its inference deadline."""


class ImageOutputRepetition(ImageOutputError):
    """Generation stopped making progress; do not index its partial output."""


_IMAGE_REPETITION = re.compile(r"(.{32,256}?)\1{7,}", re.S)
_SHORT_REPETITION = re.compile(r"(.{1,31}?)\1{127,}$", re.S)


def _image_repetition(text: str) -> dict | None:
    """Conservative runaway guard, not a deduplicator for normal OCR rows.

    Require >=8 identical blocks covering >=1024 characters. Digits, short
    repeated labels, JSON punctuation and ordinary recurring table values do
    not qualify. Keep original pixels and mark for review rather than accepting
    a shortened answer when this heuristic fires.
    """
    tail = text[-4096:]
    if len(tail) < 1024:
        return None
    if len(tail) - len(tail.rstrip()) >= 1024:
        return {"repeatedCharacters": len(tail) - len(tail.rstrip()), "periodCharacters": 1}
    # The document recognizer can stall on a short label (e.g. "DB ").
    # Require a long, uninterrupted tail; normal repeated table cells with
    # changing rows and purely numeric patterns must not be rejected.
    short = _SHORT_REPETITION.search(tail)
    if short and len(short.group()) >= 1024 and any(c.isalpha() for c in short.group(1)):
        return {"repeatedCharacters": len(short.group()), "periodCharacters": len(short.group(1))}
    for match in _IMAGE_REPETITION.finditer(tail):
        unit = match.group(1)
        if len(match.group()) >= 1024 and len(set(unit)) >= 8 and sum(c.isalpha() for c in unit) >= 12:
            return {"repeatedCharacters": len(match.group()), "periodCharacters": len(unit)}
    return None


def _image_options(model: str) -> dict:
    options = {"num_predict": VLM_MAX_OUTPUT_TOKENS, "num_ctx": VLM_CONTEXT_WINDOW_TOKENS,
               "temperature": 0, "top_p": 1, "repeat_penalty": 1,
               "presence_penalty": 0, "frequency_penalty": 0}
    return options


class _OllamaChatOpenAI(ChatOpenAI):
    """Ollama accepts max_tokens, not LangChain's max_completion_tokens."""

    def _get_request_payload(self, input_, *, stop=None, **kwargs):
        payload = super()._get_request_payload(input_, stop=stop, **kwargs)
        if "max_completion_tokens" in payload:
            payload["max_tokens"] = payload.pop("max_completion_tokens")
        return payload


def _ollama_chat_url(base_url: str) -> str:
    parts = urlsplit(base_url or "http://127.0.0.1:11434/v1")
    path = parts.path.rstrip("/")
    if path.endswith("/v1"):
        path = path[:-3]
    return urlunsplit((parts.scheme, parts.netloc, f"{path}/api/chat", parts.query, ""))


async def _ollama_image_request(settings: dict, model: str, image_b64: str, prompt: str,
                                *, options: dict | None = None, json_format: bool | None = None,
                                serial_decode: bool | None = None, diagnostics_out: dict | None = None,
                                output_schema: dict | None = None) -> str:
    # A single native message avoids the OpenAI adapter splitting text/image
    # into separate messages. num_ctx bounds the KV cache, including for Qwen.
    payload = {
        "model": model,
        "messages": [{"role": "user", "content": prompt, "images": [image_b64]}],
        "stream": True,
        "think": False,
        "truncate": False,
        "options": options if options is not None else _image_options(model),
    }
    if output_schema is not None:
        payload['format'] = output_schema
    elif json_format is True or (json_format is None and '"kind"' in prompt and "JSON" in prompt):
        payload["format"] = "json"
    if serial_decode is None:
        # Narrow, tested workaround for Qwen3.8 MLX vision in Ollama 0.40.1.
        # Other models and text-only chat keep their original execution path.
        serial_decode = model.rsplit("/", 1)[-1].lower().startswith("qwen3.8:") and model.lower().endswith("-mlx")
    if serial_decode:
        # Ollama 0.40.1 MLX parks speculative drafting for logprobs requests.
        # Per-request diagnostic/workaround only; no persistent runtime edits.
        # https://github.com/ollama/ollama/blob/v0.40.1/mlxrunner/speculate.go
        payload["logprobs"] = True
    headers = {}
    if settings.get("api_key"):
        headers["Authorization"] = f"Bearer {settings['api_key']}"

    started = time.monotonic()
    output_cap = payload["options"]["num_predict"]
    diagnostics = {"provider": "ollama", "model": model, "maxOutputTokens": output_cap,
                   "contextWindowTokens": payload["options"]["num_ctx"], "serialDecode": serial_decode,
                   "outputCharacters": 0, "thinkingCharacters": 0,
                   "streamEvents": 0, "emptyContentEvents": 0,
                   "firstEventSeconds": None, "firstContentSeconds": None,
                   "lastContentSeconds": None}

    def record_failure(error, reason):
        diagnostics.setdefault("reason", reason)
        diagnostics["elapsedSeconds"] = round(time.monotonic() - started, 3)
        error.diagnostics = dict(diagnostics)
        if diagnostics_out is not None:
            diagnostics_out.update(diagnostics)
        _LOGGER.warning("Image extraction failed: %s", json.dumps(diagnostics, ensure_ascii=False))
        return error

    async def request():
        output: list[str] = []
        tail = ""
        checked_characters = 0
        empty_run = 0
        last_progress = started
        async with httpx.AsyncClient(timeout=VLM_TIMEOUT_SECONDS, headers=headers) as client:
            async with client.stream("POST", _ollama_chat_url(settings.get("base_url", "")), json=payload) as response:
                response.raise_for_status()
                async for line in response.aiter_lines():
                    if not line.strip():
                        continue
                    event = json.loads(line)
                    if not isinstance(event, dict):
                        raise ImageOutputError("Ollama image response failed")
                    if event.get("error"):
                        # Keep a bounded diagnostic, never retry a failed MLX
                        # kernel/cache operation or accept its partial JSON.
                        diagnostics.update(reason="provider_runtime_error", providerError=str(event["error"])[:400])
                        raise ImageOutputError("Image provider runtime failed; review required")
                    message = event.get("message") or {}
                    content = message.get("content", "")
                    if not isinstance(content, str):
                        raise ImageOutputError("Invalid Ollama image content")
                    now = time.monotonic()
                    elapsed = round(now - started, 3)
                    diagnostics['streamEvents'] += 1
                    if diagnostics['firstEventSeconds'] is None:
                        diagnostics['firstEventSeconds'] = elapsed
                    output.append(content)
                    diagnostics["outputCharacters"] += len(content)
                    thinking = str(message.get("thinking") or "")
                    diagnostics["thinkingCharacters"] += len(thinking)
                    if content:
                        if diagnostics['firstContentSeconds'] is None:
                            diagnostics['firstContentSeconds'] = elapsed
                        diagnostics['lastContentSeconds'] = elapsed
                    if content or thinking:
                        empty_run = 0
                        last_progress = now
                    elif not event.get('done'):
                        empty_run += 1
                        diagnostics['emptyContentEvents'] += 1
                        # UTF-8 assembly can produce a few empty deltas. Hundreds
                        # of empty decoded tokens over 15 seconds are a stalled
                        # generation, not useful progress or a transport timeout.
                        if empty_run >= 128 and now - last_progress >= 15:
                            diagnostics.update(reason='empty_token_loop', consecutiveEmptyEvents=empty_run)
                            raise ImageOutputRepetition('Image generation emitted empty decoded tokens without progress')
                    if event.get("done"):
                        diagnostics.update(finishReason=event.get("done_reason"), outputTokens=event.get("eval_count"),
                                           promptTokens=event.get("prompt_eval_count"), cachedPromptTokens=event.get("prompt_eval_cached_count"),
                                           loadSeconds=(event.get("load_duration") or 0)/1e9,
                                           prefillSeconds=(event.get("prompt_eval_duration") or 0)/1e9,
                                           generationSeconds=(event.get("eval_duration") or 0)/1e9)
                    tail = (tail + content)[-4096:]
                    if diagnostics["outputCharacters"] - checked_characters >= 64 or event.get("done"):
                        checked_characters = diagnostics["outputCharacters"]
                        repeated = _image_repetition(tail)
                        if repeated:
                            diagnostics.update(reason="repetition", **repeated)
                            raise ImageOutputRepetition("Image output repeated without progress; generation cancelled")
                    if event.get("done"):
                        if event.get("done_reason") == "length":
                            diagnostics["reason"] = "output_limit"
                            raise ImageOutputTruncated("Image output reached its token limit")
                        if event.get("done_reason") != "stop":
                            raise ImageOutputError("Image response did not finish normally")
                        if isinstance(event.get("eval_count"), int) and event["eval_count"] > output_cap:
                            raise ImageOutputError("Image provider exceeded the requested token limit")
                        text = "".join(output).strip()
                        if not text:
                            raise ImageOutputError("Empty image response")
                        _LOGGER.info(
                            "Image extraction completed: provider=ollama model=%s output_tokens=%s prompt_tokens=%s",
                            model, event.get("eval_count"), event.get("prompt_eval_count"),
                        )
                        if diagnostics_out is not None:
                            diagnostics_out.update(diagnostics, elapsedSeconds=round(time.monotonic()-started, 3))
                        return text
        raise ImageOutputError("Image stream ended without a completion event")

    try:
        # Total deadline includes model loading, prefill and streaming, not the
        # wait for the shared inference lock. Cancellation closes the stream.
        return await asyncio.wait_for(request(), timeout=VLM_TIMEOUT_SECONDS)
    except ImageOutputError as exc:
        record_failure(exc, "invalid_response")
        raise
    except (TimeoutError, httpx.TimeoutException) as exc:
        raise record_failure(ImageAnalysisTimeout("Image analysis exceeded its time limit"), "timeout") from exc
    except httpx.HTTPStatusError as exc:
        raise record_failure(ImageOutputError(f"Image provider returned HTTP {exc.response.status_code}"), "provider_http_error") from exc
    except (httpx.HTTPError, json.JSONDecodeError, AttributeError) as exc:
        raise record_failure(ImageOutputError("Invalid or interrupted image response"), "invalid_response") from exc


def _ollama_image_to_text(settings: dict, model: str, image_b64: str, prompt: str, *, output_schema=None) -> str:
    # The synchronous extractor can also be called by an async worker. Run the
    # cancellable HTTP request on its own loop without nesting asyncio.run().
    with ThreadPoolExecutor(max_workers=1) as executor:
        return executor.submit(
            asyncio.run, _ollama_image_request(settings, model, image_b64, prompt, output_schema=output_schema)
        ).result()


@lru_cache(maxsize=12)
def _vlm_client(provider: str, model: str, base_url: str, api_key: str):
    """설정 조합별 LangChain 클라이언트. 설정 변경 시 새 키로 자동 교체된다."""
    if provider == "google":
        from api.generation_options import google_native_thinking_options
        return ChatGoogleGenerativeAI(
            model=model, google_api_key=api_key, temperature=0,
            **google_native_thinking_options(model),
            max_output_tokens=VLM_MAX_OUTPUT_TOKENS, timeout=VLM_TIMEOUT_SECONDS,
            max_retries=0,
        )
    if provider in {"lmstudio", "ollama", "vllm"}:
        default_url = "http://127.0.0.1:11434/v1" if provider == "ollama" else "http://127.0.0.1:1234/v1"
        client_class = _OllamaChatOpenAI if provider == "ollama" else ChatOpenAI
        return client_class(
            model=model,
            base_url=base_url or ("http://127.0.0.1:8000/v1" if provider == "vllm" else default_url),
            api_key=api_key or "local",
            temperature=0,
            max_tokens=VLM_MAX_OUTPUT_TOKENS,
            timeout=VLM_TIMEOUT_SECONDS,
            max_retries=0,
            extra_body=_local_extra_body(provider),
        )
    from api.generation_options import generation_options, output_token_options
    return ChatOpenAI(
        model=model, api_key=api_key, **generation_options('openai',model),
        **output_token_options('openai', model, VLM_MAX_OUTPUT_TOKENS), timeout=VLM_TIMEOUT_SECONDS, max_retries=0,
    )


def _vlm_image_block(data_url: str, provider: str) -> dict:
    """provider별 langchain image block 포맷."""
    if provider != "google":
        return {"type": "image_url", "image_url": {"url": data_url}}
    return {"type": "image_url", "image_url": data_url}


def image_to_text(image_bytes: bytes, mime: str, prompt: str, model: str = LLM_MODEL, *, output_schema: dict | None = None) -> str:
    """이미지 bytes를 VLM에 던져 텍스트로 받는다."""
    settings = _active_vlm()
    active_model = settings["model"] or model
    image_b64 = base64.b64encode(image_bytes).decode()
    data_url = f"data:{mime};base64,{image_b64}"
    # Active page extraction supplies its complete block/region schema explicitly.
    # Retain the old one-field envelope only for legacy diagnostic callers.
    wrapped = output_schema is None and '[문서 전사 끝]' in prompt
    schema = output_schema
    if wrapped:
        schema = {'title':'PageTranscription','type':'object','properties':{'text':{'type':'string'}},
                  'required':['text'],'additionalProperties':False}
        prompt += '\n전사 결과 전체를 JSON 객체의 text 문자열에 넣어 반환한다.'
    elif schema is None and '"kind"' in prompt and 'JSON' in prompt:
        schema = {"type": "object"}
    def decode(raw):
        if not wrapped:
            return raw
        try:
            value = json.loads(raw)
            if set(value) != {'text'} or not isinstance(value['text'],str):
                raise ValueError('Invalid transcription envelope')
            return value['text']
        except (ValueError, TypeError) as error:
            raise ImageOutputSchemaError('VLM transcription did not match its JSON schema') from error
    if settings["provider"] == "openai-codex":
        return decode(codex_response(prompt, model=active_model, image_data_url=data_url,
            output_schema=schema))
    msg = HumanMessage(content=[
        {"type": "text", "text": prompt},
        _vlm_image_block(data_url, settings["provider"]),
    ])
    with local_inference_slot(settings["provider"]):
        if settings["provider"] == "ollama":
            return decode(_ollama_image_to_text(settings, active_model, image_b64, prompt, output_schema=schema))
        client = _vlm_client(
            settings["provider"], active_model, settings["base_url"], settings["api_key"]
        )
        if schema is not None:
            options = {'strict': True} if settings['provider'] == 'openai' else {}
            structured = client.with_structured_output(schema, method='json_schema', include_raw=True, **options).invoke([msg])
            if structured.get('parsing_error') or structured.get('parsed') is None:
                raise ImageOutputSchemaError('VLM output did not match its JSON schema')
            response = structured['raw']
            text = json.dumps(structured['parsed'], ensure_ascii=False)
        else:
            response = client.invoke([msg])
            text = response.content if isinstance(response.content, str) else str(response.content)
    reason = str(response.response_metadata.get("finish_reason", "")).upper()
    if reason in {"LENGTH", "MAX_TOKENS", "FINISHREASON.MAX_TOKENS"}:
        raise ImageOutputTruncated("Image output reached its token limit")
    if not text.strip():
        raise ImageOutputError("Empty image response")
    return decode(text)


def get_llm():
    return get_refine_llm()


def get_refine_llm():
    """Use the independently configured notice-refinement model."""
    settings = load_settings()["refine"]
    if settings["provider"] == "openai-codex":
        return _CodexRefineClient(settings["model"], settings.get("reasoning_effort"))
    return _text_llm(settings)


class RefineOutputError(ValueError):
    """A model response could not be validated as notice metadata."""


class _CodexRefineClient:
    def __init__(self, model: str, reasoning_effort: str | None = None):
        self.model = model
        self.reasoning_effort = reasoning_effort

    def with_structured_output(self, schema: type[BaseModel], **_kwargs):
        return _CodexStructuredRefine(self.model, schema, self.reasoning_effort)


class _CodexStructuredRefine:
    def __init__(self, model: str, schema: type[BaseModel], reasoning_effort: str | None = None):
        self.model = model
        self.schema = schema
        self.reasoning_effort = reasoning_effort

    def invoke(self, messages: list) -> BaseModel:
        system_text = "\n\n".join(
            str(message.content) for message in messages if isinstance(message, SystemMessage)
        )
        prompt = "\n\n".join(
            str(message.content) for message in messages if not isinstance(message, SystemMessage)
        )
        instructions = (
            f"{system_text}\n\n"
            "Return exactly one JSON object matching the following schema. "
            "Do not include markdown fences or explanatory text.\n"
            f"{json.dumps(self.schema.model_json_schema(), ensure_ascii=False)}"
        )
        raw = codex_response(prompt, model=self.model, instructions=instructions,
            output_schema=self.schema.model_json_schema(), reasoning_effort=self.reasoning_effort,
            prefer_reasoning_off=True).strip()
        if raw.startswith("```"):
            raw = raw.split("\n", 1)[-1].removesuffix("```").strip()
        try:
            return self.schema.model_validate_json(raw)
        except (ValidationError, ValueError) as exc:
            raise RefineOutputError("Codex response did not match the notice schema") from exc

    def batch(self, prompts: list, *, config=None, return_exceptions: bool = False) -> list:
        results = []
        for messages in prompts:
            try:
                results.append(self.invoke(messages))
            except Exception as exc:
                if not return_exceptions:
                    raise
                results.append(exc)
        return results


def _refine_local_reasoning(provider: str, model: str, base: str, key: str, effort):
    from api.generation_options import reasoning_off_choice
    from api.lmstudio_models import lmstudio_catalog_reasoning, lmstudio_catalog_url, lmstudio_on_alias

    if provider not in {"ollama", "lmstudio"} or (
            effort is not None and (provider, effort) != ("lmstudio", "on")):
        return effort
    try:
        headers = {"Authorization": f"Bearer {key}"}
        with httpx.Client(timeout=4) as client:
            if provider == "ollama":
                root = base.rstrip("/").removesuffix("/v1")
                response = client.post(f"{root}/api/show", json={"model": model}, headers=headers)
                response.raise_for_status()
                metadata = response.json().get("thinking")
            else:
                response = client.get(lmstudio_catalog_url(base), headers=headers)
                response.raise_for_status()
                metadata = lmstudio_catalog_reasoning(response.json(), model)
        allowed = metadata.get("values" if provider == "ollama" else "allowed_options") if metadata else None
        if isinstance(allowed, list):
            if effort is None:
                return reasoning_off_choice(allowed) if allowed not in ([False], ["off"]) else None
            if provider == "lmstudio" and lmstudio_on_alias(allowed, metadata.get("default")) is not None:
                return None
    except (httpx.HTTPError, ValueError, TypeError, AttributeError):
        pass
    return effort


def _text_llm(settings: dict):
    from api.generation_options import generation_options

    provider = settings["provider"]
    model = settings["model"] or LLM_MODEL
    api_key = settings["api_key"]
    effort = settings.get("reasoning_effort")
    if provider == "google":
        from api.generation_options import google_native_thinking_options
        return ChatGoogleGenerativeAI(
            model=model,
            google_api_key=api_key,
            temperature=0,
            **google_native_thinking_options(model),
        )

    if provider == "openai":
        return ChatOpenAI(model=model, api_key=api_key, **generation_options(provider, model, reasoning_effort=effort))

    if provider in {"lmstudio", "ollama", "vllm"}:
        default_url = {"ollama": "http://127.0.0.1:11434/v1", "vllm": "http://127.0.0.1:8000/v1",
                       "lmstudio": OPENAI_COMPAT_BASE_URL or "http://127.0.0.1:1234/v1"}[provider]
        base_url = settings["base_url"] or default_url
        key = api_key or "local"
        effort = _refine_local_reasoning(provider, model, base_url, key, effort)
        options = generation_options(provider, model, reasoning_effort=effort)
        client_class = _OllamaChatOpenAI if provider == "ollama" else ChatOpenAI
        return client_class(
            model=model,
            base_url=base_url,
            api_key=key,
            # 구조화 추출은 재현성과 사실 보존이 중요하므로 기본값을 최저로 둔다.
            temperature=options.pop("temperature"),
            extra_body=options,
            # OpenAI-compatible local models do not always emit a stop token
            # reliably for OCR/structured-output requests. Without a limit,
            # one malformed response can occupy LM Studio until its full
            # context window is exhausted and stall the entire ingest worker.
            max_tokens=_env_int("LOCAL_LLM_MAX_TOKENS", 2048),
            timeout=LOCAL_LLM_TIMEOUT_SECONDS,
            max_retries=0,
        )

    raise ValueError(f"지원하지 않는 provider: {provider}")


def _active_embedding() -> dict:
    return load_settings()["embedding"]


@lru_cache(maxsize=12)
def _embedding_client(provider: str, model: str, base_url: str, api_key: str, dimension: int):
    if provider == "mlx":
        from embedding import managed_model
        if not managed_model.supported():
            raise RuntimeError("이 환경에서는 앱 관리 MLX 임베딩을 사용할 수 없습니다.")
        if model != managed_model.MODEL or dimension != managed_model.DIMENSION:
            raise ValueError("지원하지 않는 앱 관리 임베딩 모델 또는 출력 차원입니다.")
        from retrieval.private_ai_core import CompiledEmbeddings
        return CompiledEmbeddings()

    if provider == "ollama":
        from embedding.ollama import OllamaEmbeddings
        return OllamaEmbeddings(model, base_url, api_key, dimension)

    if provider == "google":
        return GoogleGenerativeAIEmbeddings(
            model=model,
            output_dimensionality=dimension,
            google_api_key=api_key or GOOGLE_API_KEY,
        )

    if provider == "openai":
        return OpenAIEmbeddings(
            model=model,
            api_key=api_key or OPENAI_API_KEY,
            dimensions=dimension,
        )

    if provider in {"ollama", "lmstudio", "local"}:
        default_url = (
            "http://127.0.0.1:11434/v1"
            if provider in {"ollama", "local"}
            else "http://127.0.0.1:1234/v1"
        )
        return OpenAIEmbeddings(
            model=model,
            base_url=base_url or ("http://127.0.0.1:8000/v1" if provider == "vllm" else default_url),
            api_key=api_key or "local",
            dimensions=dimension,
            check_embedding_ctx_length=False,
        )

    raise ValueError(f"지원하지 않는 provider: {provider}")


def get_embeddings(settings: dict | None = None):
    value = settings or _active_embedding()
    provider = str(value.get("provider") or EMBEDDING_PROVIDER).lower()
    return _embedding_client(
        provider,
        str(value.get("model") or EMBEDDING_MODEL),
        "" if provider == "mlx" else str(value.get("base_url") or OPENAI_COMPAT_BASE_URL),
        "" if provider == "mlx" else str(value.get("api_key") or ""),
        int(value.get("dimension") or EMBEDDING_DIM),
    )
