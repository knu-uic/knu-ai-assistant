import hashlib
import json
from uuid import uuid4

from adapters.agent_runtime import conversation_session_key, session_root
from tools.backfill_chat_activity import recover_messages


def _turn(question, answer, *, failed=False, previous=None):
    request = str(uuid4())
    result = {"content": '{"error":"private input"}'} if failed else {
        "name": "documents_read", "content": '{"private":"source data"}',
    }
    return {
        "turn": {"id": request, "stage": "completed",
                 "questionHash": hashlib.sha256(question.encode()).hexdigest(),
                 "result": {"reply": answer, "toolRounds": 1, "reasoning": "unchecked"}},
        "turnSnapshot": previous,
        "messages": [
            {"role": "user", "content": question},
            {"role": "assistant", "tool_calls": [
                {"id": "call_1", "function": {"name": "documents_read", "arguments": '{"private":true}'}}]},
            {"role": "tool", "tool_call_id": "call_1", **result},
            {"role": "assistant", "content": answer},
        ],
    }


def test_backfill_uses_only_linked_completed_turns(monkeypatch, tmp_path):
    monkeypatch.setenv("KNU_MANAGER_SETTINGS_PATH", str(tmp_path / "runtime-settings.json"))
    identity = uuid4()
    context = {"home_key": conversation_session_key("a", identity)}
    root = session_root("a", context["home_key"])
    (root / "snapshots").mkdir(parents=True)
    previous, unrelated = str(uuid4()), str(uuid4())
    (root / "snapshots" / f"{previous}.json").write_text(json.dumps(_turn("첫 질문", "첫 답변", failed=True)))
    (root / "snapshots" / f"{unrelated}.json").write_text(json.dumps(_turn("첫 질문", "다른 답변")))
    newest = _turn("둘째 질문", "둘째 답변", previous=previous)
    (root / "state.json").write_text(json.dumps(newest))
    last = newest["turn"]["id"]
    messages = [{"role": role, "content": text} for role, text in [
        ("user", "첫 질문"), ("assistant", "첫 답변"),
        ("user", "둘째 질문"), ("assistant", "둘째 답변"),
    ]]

    recovered, count = recover_messages("a", identity, messages, context, last)
    assert count == 2
    for index, status in [(1, "failed"), (3, "completed")]:
        activity = recovered[index]["tool_activity"][0]
        assert set(activity) == {"id", "status", "label"}
        assert activity["label"] == "문서 원문 읽기"
        assert activity["status"] == status
    assert recover_messages("a", identity, recovered, context, last) == (recovered, 0)
    assert recover_messages("b", identity, messages, context, last) == (messages, 0)
    assert recover_messages("a", identity, messages, context, uuid4()) == (messages, 0)

    altered = messages.copy()
    altered[1] = {"role": "assistant", "content": "다른 답변"}
    result, count = recover_messages("a", identity, altered, context, last)
    assert count == 1 and "tool_activity" not in result[1]

    duplicated = messages[:2] + messages
    result, count = recover_messages("a", identity, duplicated, context, last)
    assert count == 1 and "tool_activity" not in result[1] and "tool_activity" not in result[3]
