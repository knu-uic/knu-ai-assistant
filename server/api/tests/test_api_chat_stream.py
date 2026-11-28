import asyncio
import json
from contextlib import aclosing
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient

from api.deps import create_portal_access_token
from api.main import app
from interfaces.http.schemas.chat import ChatRequest


def _parse_events(text: str) -> list[tuple[str, str]]:
    events = []
    for block in text.strip().split("\n\n"):
        lines = dict(line.split(": ", 1) for line in block.split("\n") if ": " in line)
        events.append((lines.get("event"), lines.get("data")))
    return events


@pytest.mark.real_auth
def test_stream_emits_step_answer_done(monkeypatch):
    import interfaces.http.client.chat as chat

    async def active(student_id):
        return {"model": "test", "provider": "openai", "secret": {"api_key": "test"}}

    async def answer(student_id, question, history):
        assert student_id == "20260001"
        assert question == "장학금?"
        return "6월 1일부터입니다."

    monkeypatch.setattr(chat, "_active_account", active)
    monkeypatch.setattr(chat, "answer", answer)
    with TestClient(app) as client:
        token = create_portal_access_token("20260001")
        response = client.post("/api/chat/stream", json={"question": "장학금?"},
                               headers={"Authorization": f"Bearer {token}"})

    assert response.status_code == 200
    assert response.headers["content-type"].startswith("text/event-stream")
    events = _parse_events(response.text)
    assert [name for name, _ in events] == ["step", "token", "answer", "done"]
    assert json.loads(dict(events)["token"])["text"] == "6월 1일부터입니다."


@pytest.mark.real_auth
def test_stream_error_event_has_korean_detail(monkeypatch):
    import interfaces.http.client.chat as chat

    async def active(student_id):
        return {"model": "test", "provider": "openai", "secret": {"api_key": "test"}}

    async def fail(student_id, question, history):
        raise RuntimeError("model crashed")

    monkeypatch.setattr(chat, "_active_account", active)
    monkeypatch.setattr(chat, "answer", fail)
    with TestClient(app) as client:
        token = create_portal_access_token("20260001")
        response = client.post("/api/chat/stream", json={"question": "x"},
                               headers={"Authorization": f"Bearer {token}"})

    events = _parse_events(response.text)
    assert [name for name, _ in events] == ["step", "error", "done"]
    assert "확인" in json.loads(dict(events)["error"])["detail"]


def test_live_stream_sends_draft_before_completion_and_resets_tool_rounds(monkeypatch):
    import interfaces.http.client.chat as chat
    from api.chat_context import CURRENT_TURN

    async def verify():
        allow_completion = asyncio.Event()
        answer_completed = asyncio.Event()

        async def answer(*_):
            emit = CURRENT_TURN.get().emit
            await emit({"type": "reasoning.delta", "text": "private model reasoning"})
            await emit({"type": "message.delta", "text": "확인 중"})
            await emit({"type": "state.changed", "status": "executing_tool"})
            await emit({"type": "tool.started", "id": "search", "name": "knu_documents_search",
                        "arguments": {"query": "private tool input"}})
            await allow_completion.wait()
            await emit({"type": "tool.completed", "id": "search"})
            await emit({"type": "tool.failed", "id": "never_started"})
            await emit({"type": "tool.started", "id": "read", "name": "documents_read"})
            await emit({"type": "tool.failed", "id": "read", "error": "private tool error"})
            await emit({"type": "state.changed", "status": "streaming"})
            await emit({"type": "reasoning.summary.delta", "text": "공식 자료에서 확인함", "newBlock": True})
            await emit({"type": "message.delta", "text": "학내"})
            await emit({"type": "message.delta", "text": " 강의실"})
            answer_completed.set()
            return "학내 강의실입니다."

        monkeypatch.setattr(chat, "answer", answer)
        async with aclosing(chat._live_chat_frames("20260001", ChatRequest(question="어디?"))) as stream:
            name, data = _parse_events(await anext(stream))[0]
            assert (name, json.loads(data)) == ("draft", {"text": "확인 중"})
            assert not answer_completed.is_set()
            name, data = _parse_events(await anext(stream))[0]
            assert name == "step" and json.loads(data)["reset"] is True
            assert json.loads(data)["status"] == "executing_tool"
            name, data = _parse_events(await anext(stream))[0]
            assert (name, json.loads(data)) == ("tool", {
                "id": "search", "label": "학교 자료 검색", "status": "running", "text_before": "확인 중",
            })
            assert not answer_completed.is_set()
            allow_completion.set()
            remaining = [_parse_events(frame)[0] async for frame in stream]
            assert [name for name, _ in remaining] == [
                "tool", "tool", "tool", "step", "reasoning_summary", "draft", "draft", "answer", "done",
            ]
            assert [json.loads(data)["status"] for _, data in remaining[:3]] == ["completed", "running", "failed"]
            assert json.loads(remaining[4][1]) == {"text": "공식 자료에서 확인함", "new_block": True}
            assert all("private" not in data for _, data in remaining)
            assert json.loads(remaining[-2][1])["answer"] == "학내 강의실입니다."

    asyncio.run(verify())


def test_live_conversation_can_commit_after_transport_disconnects(monkeypatch):
    import interfaces.http.client.chat as chat

    async def verify():
        finish = asyncio.Event()
        committed = asyncio.Event()

        async def generate(*_, on_event):
            for _ in range(128):
                await on_event({"type": "message.delta", "text": "응답 "})
            await finish.wait()
            committed.set()
            return {"answer": "응답 저장 완료"}

        monkeypatch.setattr(chat, "generate_chat", generate)
        request = ChatRequest(question="질문", conversation_id=uuid4(), request_id=uuid4())
        async with aclosing(chat._live_chat_frames("20260001", request)) as stream:
            assert _parse_events(await anext(stream))[0][0] == "draft"
            assert not committed.is_set()
        finish.set()
        await asyncio.wait_for(committed.wait(), timeout=1)

    asyncio.run(verify())


@pytest.mark.real_auth
def test_timeline_stream_and_saved_turn_share_the_same_order(monkeypatch):
    from contextlib import asynccontextmanager
    import interfaces.http.client.chat as chat
    from api.chat_context import CURRENT_TURN

    class StoredTurn:
        replayed = False
        context_state = None
        conversation = {"id": uuid4(), "messages": []}

        async def finish(self, answer, state, tool_activity, *, timeline):
            self.conversation["messages"].append({"role": "assistant", "content": answer, "timeline": timeline})

    @asynccontextmanager
    async def turn(*_):
        yield StoredTurn()

    async def account(_):
        return {"model": "test"}

    async def answer(*_):
        ctx = CURRENT_TURN.get()
        ctx.context_usage = {"provider": "openai-codex", "model": "test", "window": 128000,
                             "input_tokens": 7200, "estimated": False}
        await ctx.emit({"type": "context.usage", "usage": ctx.context_usage})
        for event in [
            {"type": "state.changed", "status": "prompting"},
            {"type": "state.changed", "status": "streaming"},
            {"type": "reasoning.delta", "text": "private analysis"},
            {"type": "message.delta", "id": "preface", "text": "먼저 과제를 확인합니다."},
            {"type": "message.interim", "id": "preface", "phase": "commentary", "text": "먼저 과제를 확인합니다."},
            {"type": "tool.started", "id": "tasks", "name": "knu_tasks_list", "arguments": {"private": True}},
            {"type": "tool.completed", "id": "tasks"},
            {"type": "state.changed", "status": "prompting"},
            {"type": "state.changed", "status": "streaming"},
            {"type": "message.interim", "id": "middle", "phase": "partial_answer", "text": "공지 원문에 이어서 확인합니다."},
            {"type": "tool.started", "id": "notice", "name": "knu_documents_lookup"},
            {"type": "tool.failed", "id": "notice", "error": "private error"},
            {"type": "tool.started", "id": "search", "name": "knu_documents_search"},
            {"type": "tool.completed", "id": "search"},
            {"type": "message.delta", "id": "final", "text": "확인한 내용"},
        ]:
            await ctx.emit(event)
        return "확인한 내용입니다."

    monkeypatch.setattr(chat, "answer", answer)
    monkeypatch.setattr(chat, "_active_account", account)
    monkeypatch.setattr(chat.conversation_repository, "conversation_turn", turn)
    with TestClient(app) as client:
        response = client.post("/api/chat/stream?live=true&timeline=true", headers={
            "Authorization": f"Bearer {create_portal_access_token('20260001')}",
        }, json={"question": "질문", "conversation_id": str(uuid4()), "request_id": str(uuid4())})
    assert response.status_code == 200
    frames = [(name, json.loads(data)) for name, data in _parse_events(response.text)]
    assert all(name not in ("draft", "tool", "error") for name, _ in frames)
    assert "private" not in response.text
    assert dict(frames)["context_usage"]["input_tokens"] == 7200
    stages = [data for name, data in frames if name == 'step' and data.get('status')]
    assert [(stage['status'], stage['label']) for stage in stages] == [
        ('prompting', '답변 준비 중'), ('streaming', '생각중'),
        ('prompting', '답변 준비 중'), ('streaming', '생각중'),
    ]
    streamed = [data['item'] for name, data in frames if name == 'timeline' and data['op'] == 'item']
    saved = dict(frames)['answer']['conversation']['messages'][-1]
    assert saved['timeline'][:-1] == streamed
    assert [item['type'] for item in saved['timeline']] == [
        'text', 'tool_started', 'tool_finished', 'text', 'tool_started', 'tool_finished',
        'tool_started', 'tool_finished', 'final_answer',
    ]
    assert [item['seq'] for item in saved['timeline']] == list(range(1, 10))
    assert saved['timeline'][-1]['id'] == 'final' and saved['content'] == '확인한 내용입니다.'
    assert isinstance(saved['timeline'][-1]['duration_ms'], int) and saved['timeline'][-1]['duration_ms'] >= 0
    assert saved['timeline'][-1]['context_usage'] == dict(frames)['context_usage']
    assert saved['timeline'][5]['status'] == 'failed'
