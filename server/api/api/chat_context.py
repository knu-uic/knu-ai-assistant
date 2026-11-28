"""KNU conversation ownership and remote serving metadata; no compactor."""
from __future__ import annotations

import hashlib
import json
import os
from collections.abc import Awaitable, Callable
from contextvars import ContextVar
from dataclasses import dataclass, field

import httpx
from fastapi import HTTPException

from api.chat_activity import TurnTimeline
from api.codex_oauth import CODEX_RESPONSES_URL, _codex_headers


@dataclass
class TurnContext:
    state: dict | None = None
    stats: dict | None = None
    tool_activity: list[dict] = field(default_factory=list)
    notice_rankings: dict = field(default_factory=dict)
    conversation_id: str | None = None
    request_id: str | None = None
    reasoning_effort: str | None = None
    on_event: Callable[[dict], Awaitable[None]] | None = None
    timeline: TurnTimeline = field(default_factory=TurnTimeline)
    final_item_id: str | None = None
    context_usage: dict | None = None

    async def emit(self, event: dict):
        frames, text_before = self.timeline.observe(event)
        if self.on_event:
            for frame in frames:
                await self.on_event({"type": "timeline.update", "update": frame})
            await self.on_event({**event, "text_before": text_before} if text_before else event)


# Product minimum working context for tool-based conversations.
MINIMUM_CONTEXT_WINDOW = 64_000
DEFAULT_CONTEXT_WINDOW = 65_536


CURRENT_TURN: ContextVar[TurnContext | None] = ContextVar("knu_chat_turn", default=None)


def credentials(account):
    if account["provider"] == "openai-codex":
        return CODEX_RESPONSES_URL.removesuffix("/responses"), _codex_headers(account["secret"])
    if account["provider"] == "openai":
        return "https://api.openai.com/v1", {"Authorization": f"Bearer {account['secret']['api_key']}"}
    return account["base_url"], {"Authorization": f"Bearer {account.get('api_key') or 'local'}"}


async def context_window(client, account, *, require_loaded=False):
    # A configured budget is not proof of a model limit. Request at least 64K
    # for normal agent work, and verify provider metadata separately.
    try:
        configured = json.loads(os.environ.get("KNU_CHAT_CONTEXT_LIMITS", "{}"))
        if not isinstance(configured, dict):
            raise ValueError("Context limits must be a mapping")
        selected = configured.get(f"{account['provider']}:{account.get('base_url','')}:{account['model']}",
            configured.get(f"{account['provider']}:{account['model']}",configured.get(account["model"])))
        explicit = selected is not None or "KNU_CHAT_CONTEXT_WINDOW" in os.environ
        if selected is None:
            selected = os.environ.get("KNU_CHAT_CONTEXT_WINDOW", str(DEFAULT_CONTEXT_WINDOW))
        value = int(selected)
        if not MINIMUM_CONTEXT_WINDOW <= value <= 2000000:
            raise ValueError("Invalid configured context window")
    except (ValueError, TypeError):
        raise HTTPException(503, "에이전트 컨텍스트는 최소 64,000토큰이어야 합니다. 맥락 한도 설정을 확인해주세요.") from None
    if account['provider']=='openai-codex':
        from api.codex_oauth import CODEX_MODELS_URL,parse_codex_catalog
        _,headers=credentials(account)
        try:
            response=await client.get(CODEX_MODELS_URL,headers=headers,timeout=12)
            response.raise_for_status()
            entry=next((e for e in parse_codex_catalog(response.json()) if e['slug']==account['model']),None)
        except (httpx.HTTPError,ValueError):
            raise HTTPException(503,'Codex Auth 모델 메타데이터를 확인하지 못했습니다.') from None
        if not entry or not entry.get('context_window'):
            raise HTTPException(503,'선택한 Codex 모델의 컨텍스트 한도가 서버 목록에 없습니다.')
        account['_knu_codex_model_metadata'] = entry
        reported=entry['context_window']
        if reported < MINIMUM_CONTEXT_WINDOW:
            raise HTTPException(503,'선택한 모델은 최소 64,000토큰 컨텍스트 기준을 지원하지 않습니다.')
        turn=CURRENT_TURN.get()
        if turn:turn.context_limit={'source':'codex_auth_live_catalog','reported_window':reported,
                                   'window':min(value,reported) if explicit else reported}
        from api.operational_capacity import resolve
        return await resolve(account,maximum=reported,configured=value if explicit else None)
    if account["provider"] == "ollama":
        from api.operational_capacity import resolve_ollama
        return await resolve_ollama(client,account,configured=value if explicit else None,require_loaded=require_loaded)
    if account['provider']=='vllm':
        from api.operational_capacity import resolve_vllm
        return await resolve_vllm(client,account,configured=value if explicit else None)
    from api.operational_capacity import resolve
    return await resolve(account,configured=value)
