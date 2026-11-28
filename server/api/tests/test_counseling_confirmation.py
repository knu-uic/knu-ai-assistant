import json
from concurrent.futures import ThreadPoolExecutor
from threading import Event

import pytest
from fastapi.testclient import TestClient

from api import counseling_requests as requests, portal_reauth
from api.deps import create_portal_access_token
from api.main import app
from db import documents
from interfaces.http.client import chat, counseling as routes
from interfaces.mcp import server
from sync import counseling
from sync.portal_auth import PortalLoginRejected
from workers import arq_worker
from test_database_assets import database
from test_todo_refresh import student
from test_mcp import _tool_call


APPLICATION = {
    "advisor": "홍길동 교수님", "mode": "visit", "date": "2026-12-02", "time": "10:00 ~ 10:30",
    "title": "수강 상담", "content": "전공 수강 일정을 상의하고 싶습니다.", "topics": ["학업"],
}


@pytest.fixture
def portal(monkeypatch, in_memory_auth_sessions):
    sessions = {}
    logins = []

    def password(student_id, session_id):
        if in_memory_auth_sessions.get(session_id) == f"portal:{student_id}":
            return "fixture-password"
        return None

    def authenticate(student_id, value):
        assert value == "fixture-password"
        logins.append(student_id)
        return {"storage_state": {"cookies": ["valid"]}}

    monkeypatch.setattr(portal_reauth, "migrate_todo_password", lambda *_: None)
    monkeypatch.setattr(portal_reauth, "load_todo_password", password)
    monkeypatch.setattr(portal_reauth, "authenticate_portal", authenticate)
    monkeypatch.setattr(portal_reauth, "save_portal_session", sessions.__setitem__)
    monkeypatch.setattr(requests, "load_portal_session", sessions.get)
    monkeypatch.setattr(requests, "is_auth_session_active", lambda sid, owner: in_memory_auth_sessions.get(sid) == owner)
    return sessions, logins


@pytest.mark.real_auth
@pytest.mark.parametrize("platform", ["codmes", "knu_pick", "menu"])
@pytest.mark.parametrize("expired", [False, True])
def test_counseling_prepare_reconnects_in_both_apps(monkeypatch, portal, platform, expired):
    student_id = "20260001"
    sessions, logins = portal
    if expired:
        sessions[student_id] = {"cookies": ["expired"]}
    seen = []
    job_result = {}

    def prepare(owner, state, advisor, mode):
        assert (owner, advisor, mode) == (student_id, APPLICATION["advisor"], "visit")
        seen.append(state["cookies"][0])
        if state["cookies"] == ["expired"]:
            raise PortalLoginRejected("expired")
        return {"success": True, "topics": ["학업"], "slots": [{"date": APPLICATION["date"]}]}

    async def start(name, owner, *args):
        assert name == "counseling_prepare"
        job_result.update(await arq_worker.counseling_prepare({}, owner, *args))
        return "fixture-job"

    async def wait(*_):
        return {"status": "done", "result": job_result}

    monkeypatch.setattr(counseling, "prepare_online_counseling", prepare)
    monkeypatch.setattr(routes, "prepare_online_counseling", prepare)
    monkeypatch.setattr(server, "_start_counseling_job", start)
    monkeypatch.setattr(server, "_wait_for_counseling_job", wait)
    args = {"advisor": APPLICATION["advisor"], "mode": "visit"}

    async def answer(owner, _question, _history):
        _, allowed = await chat._tool_catalog()
        result = await chat._run_tool_call(allowed, "knu_prepare_online_counseling", args, owner)
        return json.dumps(result.structured_content)

    monkeypatch.setattr(chat, "school_answer", answer)
    monkeypatch.setattr(chat, "_school_settings", lambda: {})
    token = create_portal_access_token(student_id)
    with TestClient(app) as client:
        if platform == "codmes":
            result = _tool_call(client, token, "knu_prepare_online_counseling", args)
        elif platform == "menu":
            response = client.get("/api/me/counseling/options", headers={"Authorization": f"Bearer {token}"},
                                  params=args)
            assert response.status_code == 200
            result = {"result": response.json()}
        else:
            response = client.post("/api/chat", headers={"Authorization": f"Bearer {token}"},
                                   json={"question": "방문 상담 준비", "source": "school"})
            assert response.status_code == 200
            result = json.loads(response.json()["answer"])
    assert result["result"]["topics"] == ["학업"]
    assert logins == [student_id]
    assert seen == (["expired", "valid"] if expired else ["valid"])


@pytest.mark.real_auth
@pytest.mark.parametrize("lost_receipt", [False, True])
@pytest.mark.parametrize("mode", ["online", "visit"])
def test_menu_submission_is_idempotent(database, student, monkeypatch, portal, lost_receipt, mode):
    application = {**APPLICATION, "mode": mode}
    if mode == "online":
        application.update(date=None, time=None)
    monkeypatch.setattr(requests, "sync_pool", documents.sync_pool)
    student_id = student
    sessions, logins = portal
    sessions[student_id] = {"cookies": ["expired"]}
    writes, inquiry = [], []
    reached_save, release = Event(), Event()

    def submit(owner, state, advisor, mode, date, time, title, content, topics, *, before_save):
        assert owner == student_id
        if state["cookies"] == ["expired"]:
            raise PortalLoginRejected("expired")
        assert (advisor, mode, date, time, title, content, topics) == tuple(application[key] for key in (
            "advisor", "mode", "date", "time", "title", "content", "topics",
        ))
        before_save()
        writes.append(title)
        reached_save.set()
        assert release.wait(10)
        if lost_receipt:
            raise RuntimeError("connection dropped after save")
        return {"submitted": True}

    def check(owner, state, **details):
        assert owner == student_id and state["cookies"] == ["valid"] and details == application
        inquiry.append(details["title"])
        return {"submitted": bool(writes)}

    monkeypatch.setattr(counseling, "submit_online_counseling", submit)
    monkeypatch.setattr(counseling, "check_counseling_submission", check)

    mobile = create_portal_access_token(student_id)
    web = create_portal_access_token(student_id)
    other = create_portal_access_token("20980002")
    bearer = lambda token: {"Authorization": f"Bearer {token}"}
    route = "/api/me/counseling/requests"

    with TestClient(app) as client, ThreadPoolExecutor(max_workers=1) as thread:
        assert client.get(route, headers=bearer(mobile)).json() == {"items": []}
        assert client.post(route, headers=bearer(mobile), json={**application, "title": " "}).status_code == 422
        assert not writes and not logins
        future = thread.submit(client.post, route, headers=bearer(mobile), json=application)
        try:
            assert reached_save.wait(10)
            pending = client.get(route, headers=bearer(web)).json()["items"][0]
            assert pending["status"] == "verification_required"
            assert "content" not in pending
            url = f"{route}/{pending['confirmation_id']}/confirm"
            assert client.get(route, headers=bearer(other)).json() == {"items": []}
            assert client.post(url, headers=bearer(other)).status_code == 404
            assert client.post(url, headers=bearer(web)).json() == {"status": "submitting"}
        finally:
            release.set()
        first = future.result(timeout=10).json()
        assert first["status"] == ("verification_required" if lost_receipt else "submitted")
        assert client.post(url, headers=bearer(web)).json()["status"] == "submitted"
        assert client.post(url, headers=bearer(mobile)).json()["status"] == "submitted"
        repeated = client.post(route, headers=bearer(web), json=application).json()
        assert repeated["status"] == "submitted" and repeated["confirmation_id"] == pending["confirmation_id"]
        history = client.get(route, headers=bearer(web)).json()["items"]
        assert len(history) == 1 and history[0]["status"] == "submitted"
    assert logins == [student_id]
    assert writes == [APPLICATION["title"]]
    assert len(inquiry) == int(lost_receipt)
