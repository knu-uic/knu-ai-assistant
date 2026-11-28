import asyncio
import json
import pytest
from fastapi.testclient import TestClient
from api.deps import create_portal_access_token
from api.main import app

@pytest.mark.real_auth
def test_chat_does_not_fall_back_to_school_account(monkeypatch):
    import interfaces.http.client.chat as chat

    async def missing(student_id, account_id=None):
        return None

    monkeypatch.setattr(chat, "get_account", missing)
    with TestClient(app) as client:
        token = create_portal_access_token("20260001")
        result = client.post("/api/chat", json={"question": "test"},
                             headers={"Authorization": f"Bearer {token}"})
    assert result.status_code == 409


@pytest.mark.real_auth
def test_codex_login_session_cannot_be_polled_by_another_student():
    import interfaces.http.client.llm_accounts as accounts

    accounts._login_sessions["owner-session"] = {
        "student_id": "20260001", "expires_at": 9999999999,
        "interval": 5, "last_poll": 0,
    }
    try:
        with TestClient(app) as client:
            token = create_portal_access_token("20260002")
            result = client.get("/api/me/llm/codex/login/owner-session",
                                headers={"Authorization": f"Bearer {token}"})
        assert result.status_code == 404
    finally:
        accounts._login_sessions.pop("owner-session", None)


def test_web_tool_catalog_excludes_submission_tool():
    import interfaces.http.client.chat as chat

    definitions, allowed = asyncio.run(chat._tool_catalog())
    names = {item["name"] for item in definitions}
    assert {"knu_documents_lookup", "knu_documents_search"} <= names
    assert "documents_read" in names
    assert "knu_search_notices" not in names
    assert "knu_search_notice_chunks" not in names
    assert "knu_search_notice_details" not in names
    assert "knu_prepare_online_counseling" in names
    assert "knu_submit_online_counseling" not in names
    assert "knu_submit_online_counseling" not in allowed


@pytest.mark.real_auth
def test_chat_school_selection_does_not_use_personal_account(monkeypatch):
    import interfaces.http.client.chat as chat

    students = []

    async def school(student_id, question, history):
        students.append(student_id)
        return "학교 답변"

    async def personal(student_id, question, history):
        raise AssertionError("개인 모델을 호출하면 안 됩니다")

    monkeypatch.setattr(chat, "school_answer", school)
    monkeypatch.setattr(chat, "answer", personal)
    with TestClient(app) as client:
        token = create_portal_access_token("20260001")
        result = client.post("/api/chat", json={"question": "안녕", "source": "school"},
                             headers={"Authorization": f"Bearer {token}"})
    assert result.status_code == 200
    assert result.json() == {"answer": "학교 답변"}
    assert students == ["20260001"]


def test_school_chat_rejects_nonlocal_endpoint(monkeypatch):
    import interfaces.http.client.chat as chat

    monkeypatch.setattr(chat, "load_settings", lambda: {"school_chat": {
        "enabled": True, "provider": "ollama", "model": "school-model",
        "base_url": "https://external.example/v1",
    }})
    with pytest.raises(Exception, match="로컬 주소"):
        chat._school_settings()


def test_school_and_personal_gemini_use_separate_keys(monkeypatch):
    import interfaces.http.client.chat as chat

    used = []

    async def account(student_id, account_id=None):
        return {"provider": "google", "model": "personal-model",
                "secret": {"api_key": "personal-key"}}

    async def completion(student_id, question, history, settings):
        used.append((settings["model"], settings["api_key"]))
        return "ok"

    monkeypatch.setattr(chat, "get_account", account)
    monkeypatch.setattr(chat, "_agent_answer", completion)
    monkeypatch.setattr(chat, "load_settings", lambda: {"school_chat": {
        "enabled": True, "provider": "google", "model": "school-model",
        "base_url": "", "api_key": "school-key",
    }})
    assert asyncio.run(chat.answer("20260001", "안녕", [])) == "ok"
    assert asyncio.run(chat.school_answer("20260001", "안녕", [])) == "ok"
    assert used == [("personal-model", "personal-key"), ("school-model", "school-key")]
