import asyncio
import base64
import json
from types import SimpleNamespace

import httpx
import pytest
from langchain_core.messages import AIMessage, HumanMessage
from langchain_openai import ChatOpenAI
from pydantic import BaseModel

import model


SETTINGS = {"provider": "ollama", "model": "gemma-test", "base_url": "http://local.test/v1", "api_key": ""}
ASYNC_CLIENT = httpx.AsyncClient


@pytest.fixture(autouse=True)
def isolated_mock_inference_lock(monkeypatch, tmp_path):
    # Mock HTTP requests must not queue behind an unrelated real model run.
    monkeypatch.setattr(model, "_LOCAL_INFERENCE_LOCK_PATH", tmp_path / "mock-inference.lock")


def install_native_response(monkeypatch, events, requests):
    def handle(request):
        requests.append(request)
        return httpx.Response(200, text="\n".join(json.dumps(event) for event in events))

    monkeypatch.setattr(
        model.httpx, "AsyncClient",
        lambda **kwargs: ASYNC_CLIENT(transport=httpx.MockTransport(handle), **kwargs),
    )
    monkeypatch.setattr(model, "_active_vlm", lambda: SETTINGS)


def test_native_image_wire_options_and_early_stop(monkeypatch):
    requests = []
    install_native_response(monkeypatch, [
        {"message": {"content": "normal "}, "done": False},
        {"message": {"content": "answer"}, "done": True, "done_reason": "stop", "eval_count": 2},
    ], requests)
    assert model.image_to_text(b"test-image", "image/png", "read this") == "normal answer"
    assert len(requests) == 1
    assert str(requests[0].url) == "http://local.test/api/chat"
    payload = json.loads(requests[0].content)
    assert payload["messages"] == [{
        "role": "user", "content": "read this", "images": [base64.b64encode(b"test-image").decode()],
    }]
    assert payload["think"] is False
    assert payload["truncate"] is False
    assert payload["options"] == {
        "num_predict": 8192, "num_ctx": 16384, "temperature": 0, "top_p": 1,
        "repeat_penalty": 1, "presence_penalty": 0, "frequency_penalty": 0,
    }
    assert "max_thinking_tokens" not in payload
    assert "max_completion_tokens" not in payload


@pytest.mark.parametrize("events,error", [
    ([{"message": {"content": '{"ocrText":"partial'}, "done": True, "done_reason": "length"}], model.ImageOutputTruncated),
    ([{"message": {"content": "partial"}, "done": False}], model.ImageOutputError),
    ([{"message": {"content": ""}, "done": True, "done_reason": "stop"}], model.ImageOutputError),
    ([{"error": "provider failed"}], model.ImageOutputError),
    ([{"message": {"content": "partial"}, "done": True, "done_reason": "unknown"}], model.ImageOutputError),
    ([{"message": {"content": []}}], model.ImageOutputError),
    ([{"message": {"content": "answer"}, "done": True, "done_reason": "stop", "eval_count": 8193}], model.ImageOutputError),
])
def test_native_failures_never_return_partial_or_retry(monkeypatch, events, error):
    requests = []
    install_native_response(monkeypatch, events, requests)
    with pytest.raises(error):
        model.image_to_text(b"image", "image/png", "read")
    assert len(requests) == 1


def test_total_deadline_cancels_even_when_stream_keeps_producing(monkeypatch):
    closed = []

    class EndlessStream(httpx.AsyncByteStream):
        async def __aiter__(self):
            while True:
                await asyncio.sleep(0.005)
                yield b'{"message":{"content":"repeat"},"done":false}\n'

        async def aclose(self):
            closed.append(True)

    monkeypatch.setattr(model, "VLM_TIMEOUT_SECONDS", 0.04)
    monkeypatch.setattr(model, "_active_vlm", lambda: SETTINGS)
    monkeypatch.setattr(
        model.httpx, "AsyncClient", lambda **kwargs: ASYNC_CLIENT(
            transport=httpx.MockTransport(lambda _: httpx.Response(200, stream=EndlessStream())), **kwargs,
        ),
    )
    with pytest.raises(model.ImageAnalysisTimeout):
        model.image_to_text(b"image", "image/png", "read")
    assert closed


@pytest.mark.parametrize("status,body", [(200, "not JSON"), (400, '{"error":"bad request"}')])
def test_native_protocol_failure_does_not_retry(monkeypatch, status, body):
    requests = []

    def handle(request):
        requests.append(request)
        return httpx.Response(status, text=body)

    monkeypatch.setattr(model, "_active_vlm", lambda: SETTINGS)
    monkeypatch.setattr(model.httpx, "AsyncClient", lambda **kwargs: ASYNC_CLIENT(
        transport=httpx.MockTransport(handle), **kwargs,
    ))
    with pytest.raises(model.ImageOutputError):
        model.image_to_text(b"image", "image/png", "read")
    assert len(requests) == 1


def test_native_sync_extractor_can_be_called_inside_async_worker(monkeypatch):
    install_native_response(monkeypatch, [
        {"message": {"content": "answer"}, "done": True, "done_reason": "stop"},
    ], [])

    async def worker():
        return model.image_to_text(b"image", "image/png", "read")

    assert asyncio.run(worker()) == "answer"


@pytest.mark.parametrize("url,expected", [
    ("", "http://127.0.0.1:11434/api/chat"),
    ("https://local.test/proxy/v1/", "https://local.test/proxy/api/chat"),
    ("https://local.test", "https://local.test/api/chat"),
])
def test_native_url_preserves_proxy_prefix(url, expected):
    assert model._ollama_chat_url(url) == expected


def test_ollama_text_wire_limit_survives_structured_output():
    requests = []

    def handle(request):
        requests.append(json.loads(request.content))
        return httpx.Response(200, json={
            "id": "test", "object": "chat.completion", "created": 1, "model": "gemma-test",
            "choices": [{"index": 0, "message": {"role": "assistant", "content": '{"title":"ok"}'}, "finish_reason": "stop"}],
            "usage": {"prompt_tokens": 3, "completion_tokens": 4, "total_tokens": 7},
        })

    class Result(BaseModel):
        title: str

    client = model._OllamaChatOpenAI(
        model="gemma-test", api_key="local", base_url="http://local.test/v1",
        max_tokens=2048, timeout=180, max_retries=0,
        extra_body=model._local_extra_body("ollama"),
        http_client=httpx.Client(transport=httpx.MockTransport(handle)),
    )
    try:
        response = client.with_structured_output(Result, method="json_schema").invoke([HumanMessage(content="read")])
        assert response.title == "ok"
        assert requests[0]["max_tokens"] == 2048
        assert "max_completion_tokens" not in requests[0]
        assert requests[0]["reasoning_effort"] == "none"
        assert requests[0]["response_format"]["type"] == "json_schema"
    finally:
        client.root_client.close()


def test_only_ollama_gets_legacy_token_field():
    client = model._text_llm(SETTINGS)
    assert isinstance(client, model._OllamaChatOpenAI)
    assert client.request_timeout == 180
    assert client.max_retries == 0
    cloud = ChatOpenAI(model="gpt-test", api_key="test", max_tokens=4096)
    payload = cloud._get_request_payload([HumanMessage(content="read")])
    assert payload["max_completion_tokens"] == 4096
    assert "max_tokens" not in payload


@pytest.mark.parametrize("provider, effort, metadata, wire", [
    ("ollama", None, {"values": [False, "low", "xhigh"], "default": "xhigh"}, "none"),
    ("ollama", None, {"values": [False], "default": False}, None),
    ("ollama", "xhigh", None, "xhigh"),
    ("lmstudio", None, {"allowed_options": ["off", "on"], "default": "on"}, "none"),
    ("lmstudio", None, {"allowed_options": ["on"], "default": "on"}, None),
    ("lmstudio", "high", None, "high"),
])
def test_refine_model_sends_saved_or_discovered_reasoning_value(monkeypatch, provider, effort, metadata, wire):
    requests = []

    def handle(request):
        requests.append(request)
        if request.url.path == "/api/show":
            assert json.loads(request.content) == {"model": "next-model"}
            return httpx.Response(200, json={"thinking": metadata})
        if request.url.path == "/api/v1/models":
            return httpx.Response(200, json={"models": [
                {"key": "next-model", "capabilities": {"reasoning": metadata}},
            ]})
        return httpx.Response(200, json={
            "id": "test", "object": "chat.completion", "created": 1, "model": "next-model",
            "choices": [{"index": 0, "message": {"role": "assistant", "content": '{"title":"ok"}'}, "finish_reason": "stop"}],
        })

    class Result(BaseModel):
        title: str

    def fake_http_client(**kwargs):
        return httpx.Client(transport=httpx.MockTransport(handle), **kwargs)

    chat_class = model._OllamaChatOpenAI if provider == "ollama" else model.ChatOpenAI
    monkeypatch.setattr(model, "httpx", SimpleNamespace(Client=fake_http_client, HTTPError=httpx.HTTPError))
    monkeypatch.setattr(model, "_OllamaChatOpenAI" if provider == "ollama" else "ChatOpenAI",
                        lambda **kwargs: chat_class(http_client=fake_http_client(), **kwargs))
    client = model._text_llm({**SETTINGS, "provider": provider, "model": "next-model", "reasoning_effort": effort})
    try:
        assert client.with_structured_output(Result, method="json_schema").invoke([HumanMessage(content="read")]).title == "ok"
        payload = json.loads(requests[-1].content)
        assert requests[-1].url.path == "/v1/chat/completions"
        assert payload.get("reasoning_effort") == wire
        assert ("reasoning_effort" in payload) == (wire is not None)
        assert len(requests) == (2 if effort is None else 1)
    finally:
        client.root_client.close()


def test_gemma4_image_uses_low_temperature_and_schema_without_changing_cap(monkeypatch):
    requests = []
    install_native_response(monkeypatch, [
        {"message": {"content": '{"kind":"photo"}'}, "done": True, "done_reason": "stop", "eval_count": 8},
    ], requests)
    monkeypatch.setattr(model, "_active_vlm", lambda: {**SETTINGS, "model": "gemma4:12b-mlx"})
    model.image_to_text(b"image", "image/png", 'JSON {"kind":"photo"}')
    payload = json.loads(requests[0].content)
    assert payload["format"]["type"] == "object"
    assert payload["options"]["temperature"] == 0
    assert payload["options"]["top_p"] == 1
    assert "top_k" not in payload["options"]
    assert payload["options"]["num_predict"] == 8192
    assert payload["options"]["repeat_penalty"] == 1
    assert payload["think"] is False


def test_output_limit_records_counts_without_retaining_partial_text(monkeypatch):
    install_native_response(monkeypatch, [
        {"message": {"content": "private partial"}, "done": True, "done_reason": "length", "eval_count": 4096, "prompt_eval_count": 543},
    ], [])
    with pytest.raises(model.ImageOutputTruncated) as error:
        model.image_to_text(b"image", "image/png", "read")
    diagnostics = error.value.diagnostics
    assert diagnostics["reason"] == "output_limit"
    assert diagnostics["outputTokens"] == 4096
    assert diagnostics["promptTokens"] == 543
    assert diagnostics["outputCharacters"] == len("private partial")
    assert "private partial" not in json.dumps(diagnostics)


def test_runaway_stream_is_cancelled_before_limit_and_never_retried(monkeypatch):
    closed, emitted, requests = [], [], []
    phrase = "스마트 홈, 스마트 워크, 스마트 빌딩, 스마트 커머스, 스마트 오피스, 스마트 헬스케어, 스마트 라이팅, 스마트 플랜트 팩토리, "

    class RepeatingStream(httpx.AsyncByteStream):
        async def __aiter__(self):
            for index in range(100):
                emitted.append(index)
                yield (json.dumps({"message": {"content": phrase * 20}, "done": False}) + "\n").encode()
        async def aclose(self):
            closed.append(True)

    def handle(request):
        requests.append(request)
        return httpx.Response(200, stream=RepeatingStream())
    monkeypatch.setattr(model, "_active_vlm", lambda: SETTINGS)
    monkeypatch.setattr(model.httpx, "AsyncClient", lambda **kwargs: ASYNC_CLIENT(transport=httpx.MockTransport(handle), **kwargs))
    with pytest.raises(model.ImageOutputRepetition) as error:
        model.image_to_text(b"image", "image/png", "read")
    assert len(requests) == 1 and closed and emitted == [0]
    assert error.value.diagnostics["reason"] == "repetition"


@pytest.mark.parametrize("text", [
    "동일 표제 " * 8,
    "0,1,0,1,0,1," * 200,
    "\n".join(f"{i}학년 | 2026 | 공통 과목 | 지원 대상" for i in range(100)),
    '{"ocrText":"' + "서로 다른 날짜와 숫자 " * 2 + '","description":"정상 그림 설명"}',
])
def test_ordinary_repeated_table_values_are_not_runaway(text):
    assert model._image_repetition(text) is None


def test_structured_output_whitespace_stall_is_runaway():
    assert model._image_repetition('{"kind":"photo"}' + " \n" * 600)


@pytest.mark.parametrize("text", ["DB " * 500, "가 " * 600, "a" * 1200])
def test_short_label_runaway_is_detected(text):
    assert model._image_repetition(text)


def test_runtime_failure_is_distinct_and_is_not_retried(monkeypatch):
    requests = []
    install_native_response(monkeypatch, [{"error": "mlx runner failed: cache: offset 10 exceeds 9 stored keys"}], requests)
    with pytest.raises(model.ImageOutputError) as error:
        model.image_to_text(b"image", "image/png", "read")
    assert len(requests) == 1
    assert error.value.diagnostics["reason"] == "provider_runtime_error"
    assert "cache" in error.value.diagnostics["providerError"]


def test_per_task_options_are_enforced_without_changing_global_limits(monkeypatch):
    requests = []
    install_native_response(monkeypatch, [{"message": {"content": "too many"}, "done": True,
                                          "done_reason": "stop", "eval_count": 513}], requests)
    options = {**model._image_options("qwen-test"), "num_predict": 512, "num_ctx": 4096}
    with pytest.raises(model.ImageOutputError):
        asyncio.run(model._ollama_image_request(SETTINGS, "qwen-test", "image", 'JSON {"kind":"photo"}',
                                              options=options, json_format=False))
    assert len(requests) == 1
    payload = json.loads(requests[0].content)
    assert "format" not in payload and payload["options"]["num_predict"] == 512
    assert model.VLM_MAX_OUTPUT_TOKENS == 8192


@pytest.mark.parametrize("name,serial", [("qwen3.8:27b-mlx", True), ("gemma4:12b-mlx", False), ("qwen3.8:27b", False)])
def test_serial_vision_workaround_is_limited_to_qwen38_mlx(monkeypatch, name, serial):
    requests = []
    install_native_response(monkeypatch, [{"message": {"content": "normal"}, "done": True,
                                          "done_reason": "stop", "eval_count": 8}], requests)
    monkeypatch.setattr(model, "_active_vlm", lambda: {**SETTINGS, "model": name})
    assert model.image_to_text(b"image", "image/png", "read") == "normal"
    assert json.loads(requests[0].content).get("logprobs", False) is serial


def test_non_ollama_image_length_is_rejected(monkeypatch):
    monkeypatch.setattr(model, "_active_vlm", lambda: {**SETTINGS, "provider": "lmstudio"})

    class Client:
        def invoke(self, messages):
            return AIMessage(content="partial", response_metadata={"finish_reason": "length"})

    monkeypatch.setattr(model, "_vlm_client", lambda *args: Client())
    with pytest.raises(model.ImageOutputTruncated):
        model.image_to_text(b"image", "image/png", "read")


def test_empty_decoded_token_loop_is_distinct_from_timeout(monkeypatch):
    requests=[]
    events=[{'message':{'content':'visible'},'done':False}]+[
        {'message':{'content':''},'done':False} for _ in range(130)]
    install_native_response(monkeypatch,events,requests)
    # Use a model-local clock so the asyncio event loop keeps its real deadline.
    from types import SimpleNamespace
    tick=iter(i*.2 for i in range(1000))
    monkeypatch.setattr(model,'time',SimpleNamespace(monotonic=lambda:next(tick)))
    with pytest.raises(model.ImageOutputRepetition) as error:
        model.image_to_text(b'image','image/png','read')
    diagnostic=error.value.diagnostics
    assert diagnostic['reason']=='empty_token_loop'
    assert diagnostic['consecutiveEmptyEvents']==128
    assert diagnostic['firstContentSeconds'] is not None
    assert diagnostic['lastContentSeconds']==diagnostic['firstContentSeconds']
    assert len(requests)==1 and 'visible' not in json.dumps(diagnostic)


def test_short_empty_utf8_deltas_are_not_stalls(monkeypatch):
    install_native_response(monkeypatch,[
        {'message':{'content':''},'done':False},
        {'message':{'content':'정상'},'done':False},
        {'message':{'content':''},'done':True,'done_reason':'stop','eval_count':3},
    ],[])
    assert model.image_to_text(b'image','image/png','read')=='정상'
