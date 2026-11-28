"""One live chat, one credential submission, independent to-do refreshes."""

import json
import os
import time
from contextlib import asynccontextmanager
from pathlib import Path
from types import SimpleNamespace
from uuid import uuid4

import anyio
import httpx
import psycopg
import pytest
import redis
from redis.asyncio import Redis

from api import auth_sessions, todo_reauth
from api.crypto import encrypt_secret
from api.deps import create_portal_access_token, portal_session_id
from api.main import app
from db import conversations, documents, lms
from interfaces.http.client import chat
from interfaces.mcp import server
from sync import portal_reports, todo_reauth as school
from test_database_assets import database
from test_todo_refresh import _todo, student


@pytest.mark.real_auth
@pytest.mark.parametrize("live, expired, credential", [
    (False, {"lms", "portal_reports"}, "shared"),
    (True, {"lms", "portal_reports"}, "shared"),
    (True, {"portal_reports"}, "shared"),
    (True, {"lms"}, "shared"),
    (False, {"portal_reports"}, "legacy"),
    (True, {"portal_reports"}, None),
])
def test_reauthentication_resumes_the_original_chat_turn(database, student, monkeypatch, live, expired, credential):
    redis_url = os.getenv("KNU_TODO_TEST_REDIS_URL")
    if not redis_url:
        pytest.skip("KNU_TODO_TEST_REDIS_URL: isolated Redis required")

    @asynccontextmanager
    async def connection():
        async with await psycopg.AsyncConnection.connect(database[0]) as conn:
            yield conn

    monkeypatch.setattr(conversations, "pool", SimpleNamespace(connection=connection))
    now = time.time_ns() // 1_000_000
    old = now - 3_600_001
    password = "fixture-password"
    initial_attempts, logins, persisted_sessions, model_results = [], [], [], []

    def store_lms(title, timestamp):
        with documents.sync_pool.connection() as conn:
            lms.store_lms_sync(conn, student, timestamp, timestamp, "web_lms", [_todo(title, "assignment")])

    store_lms("기존 과제", old if "lms" in expired else now)
    lms.store_portal_reports(student, old if "portal_reports" in expired else now, [_todo("기존 리포트", "report")])

    async def refresh(student_id, source, *, wait_seconds):
        assert student_id == student and wait_seconds > 30
        initial_attempts.append(source)
        return "needs_reconnect"

    def portal_login(student_id, value):
        assert (student_id, value) == (student, password)
        logins.append("portal_reports")
        return {"storage_state": {"cookies": []}}

    def lms_login(student_id, value, *, state, debug_dir, generate_access_token):
        assert (student_id, value) == (student, password) and not generate_access_token
        logins.append("lms")
        Path(state).write_text('{"cookies":[]}', encoding="utf-8")

    def sync_lms(student_id, *, state_path, require_linked_student):
        assert student_id == student and state_path.is_file() and require_linked_student
        store_lms("새 과제", time.time_ns() // 1_000_000)

    async def answer(student_id, question, history):
        assert question == "오늘 할 일 알려줘" and not history
        _, tools = await chat._tool_catalog()
        response = await chat._run_tool_call(tools, "knu_tasks_list", {}, student_id)
        model_results.append(response.structured_content)
        assert password not in json.dumps(response.structured_content)
        return ", ".join(item["title"] for item in response.structured_content["tasks"])

    monkeypatch.setattr(chat, "school_answer", answer)
    monkeypatch.setattr(chat, "_school_settings", lambda: {})
    from db import users
    monkeypatch.setattr(todo_reauth, "get_user", users.get_user)
    monkeypatch.setattr(server, "refresh_todo_source", refresh)
    monkeypatch.setattr(school, "authenticate_portal", portal_login)
    monkeypatch.setattr(school, "login_with_credentials", lms_login)
    monkeypatch.setattr(school, "run_lms_sync", sync_lms)
    monkeypatch.setattr(school, "save_portal_session", lambda *_: persisted_sessions.append("portal_reports"))
    monkeypatch.setattr(school, "save_session", lambda *_: persisted_sessions.append("lms"))
    monkeypatch.setattr(portal_reports, "read_portal_reports", lambda *_: [_todo("새 리포트", "report")])
    conversation_id = str(uuid4())
    request = {"question": "오늘 할 일 알려줘", "source": "school", "conversation_id": conversation_id,
               "request_id": str(uuid4())}

    async def verify():
        async with Redis.from_url(redis_url) as pool:
            owner = f"portal:{student}"
            first_token, second_token = (create_portal_access_token(student) for _ in range(2))
            first_session, second_session = (portal_session_id(token, student) for token in (first_token, second_token))
            first_headers, second_headers = ({"Authorization": f"Bearer {token}"} for token in (first_token, second_token))
            other_student = "20260002"
            other_headers = {"Authorization": f"Bearer {create_portal_access_token(other_student)}"}
            monkeypatch.setattr(auth_sessions, "_client", lambda: redis.Redis.from_url(redis_url))
            # The suite's bearer fixture is in-memory. Redis only holds the
            # records consumed by account credential lookup and migration.
            for session in (first_session, second_session):
                await pool.set(auth_sessions._key(session), owner)
            if credential == "shared":
                await anyio.to_thread.run_sync(auth_sessions.save_todo_password, student, password)
            if credential == "legacy":
                await pool.set(auth_sessions._legacy_todo_key(first_session), encrypt_secret(password), ex=60)
            assert await anyio.to_thread.run_sync(auth_sessions.load_todo_password, other_student, first_session) is None
            async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as client:
                if credential == "legacy":
                    status = await client.get("/api/auth/school-credentials", headers=first_headers)
                    assert status.json() == {"linked": True}
                    assert await pool.get(auth_sessions._legacy_todo_key(first_session)) is None
                    assert 0 < await pool.ttl(auth_sessions._school_key(student)) <= 60
                assert await anyio.to_thread.run_sync(auth_sessions.revoke_auth_session, first_session, owner)
                assert await anyio.to_thread.run_sync(auth_sessions.load_todo_password, student, first_session) is None
                response = await client.post("/api/chat/stream", params={"live": live}, headers=second_headers,
                                             json={**request, "student_id": other_student})
                assert response.status_code == 200
                saved = (await client.get(f"/api/me/conversations/{conversation_id}", headers=second_headers)).json()
                assert (await client.get(f"/api/me/conversations/{conversation_id}", headers=other_headers)).status_code == 404
            if credential:
                encrypted = await pool.get(auth_sessions._school_key(student))
                assert encrypted and password.encode() not in encrypted

        assert "event: todo_reauth" not in response.text and password not in response.text
        assert ("학교 계정을 다시 연결하고 있어요" in response.text) is bool(credential)
        events = [(event.removeprefix("event: "), json.loads(payload.removeprefix("data: ")))
                  for block in response.text.strip().split("\n\n")
                  if block.startswith("event: ") for event, payload in [block.split("\n", 1)]]
        assert events[-1][0] == "done" and len(model_results) == 1
        answer = next(value for event, value in events if event == "answer")
        messages = saved["messages"]
        assert [(message["role"], message["content"]) for message in messages] == [
            ("user", request["question"]), ("assistant", answer["answer"]),
        ]
        assert messages[-1]["timeline"][-1]["type"] == "final_answer"

    anyio.run(verify)
    has_password = bool(credential)
    assert set(initial_attempts) == expired
    assert set(logins) == set(persisted_sessions) == (expired if has_password else set())
    assert len(logins) == (len(expired) if has_password else 0)
    assert {source: data["status"] for source, data in model_results[0]["sources"].items()} == {
        source: ("refreshed" if has_password else "needs_reconnect") if source in expired else "fresh"
        for source in ("lms", "portal_reports")
    }
    assert ("새 과제" in {t["title"] for t in lms.get_lms_todo_snapshot(student)["items"]}) == ("lms" in expired and has_password)
    assert ("새 리포트" in {t["title"] for t in lms.get_lms_todo_snapshot(student)["items"]}) == ("portal_reports" in expired and has_password)


@pytest.mark.real_auth
def test_school_credential_registration_is_bound_to_authenticated_student(student, monkeypatch):
    from sync import portal_auth
    from api import sessions

    redis_url = os.getenv("KNU_TODO_TEST_REDIS_URL")
    if not redis_url:
        pytest.skip("KNU_TODO_TEST_REDIS_URL: isolated Redis required")
    other = "20260002"
    with documents.sync_pool.connection() as conn:
        conn.execute("INSERT INTO users (student_id, name) VALUES (%s, '다른 학생')", (other,))
    a, b = (create_portal_access_token(sid) for sid in (other, student))
    a_headers = {"Authorization": f"Bearer {a}"}
    b_headers = {"Authorization": f"Bearer {b}"}
    logins = []

    def authenticate(sid, password):
        logins.append(sid)
        if (sid, password) == (student, "b-valid"):
            return {"storage_state": {"cookies": []}}
        return None

    monkeypatch.setattr(auth_sessions, "_client", lambda: redis.Redis.from_url(redis_url))
    monkeypatch.setattr(portal_auth, "authenticate_portal", authenticate)
    monkeypatch.setattr(sessions, "save_portal_session", lambda sid, state: None)
    endpoint = "/api/auth/school-credentials"
    try:
        from fastapi.testclient import TestClient

        with redis.Redis.from_url(redis_url) as pool, TestClient(app) as client:
            for token, sid in ((a, other), (b, student)):
                pool.set(auth_sessions._key(portal_session_id(token, sid)), f"portal:{sid}")
            assert client.get(endpoint, headers=b_headers).json() == {"linked": False}
            assert client.put(endpoint, headers=b_headers, json={"password": "b-valid"}).json() == {"linked": True}
            assert client.get(endpoint, headers=b_headers).json() == {"linked": True}
            ciphertext = pool.get(auth_sessions._school_key(student))
            assert ciphertext and b"b-valid" not in ciphertext

            assert client.get(endpoint, params={"student_id": student}, headers=a_headers).json() == {"linked": False}
            attempt = client.put(endpoint, headers=a_headers, json={"student_id": student, "password": "b-valid"})
            assert attempt.status_code == 422 and "b-valid" not in attempt.text
            assert client.put(endpoint, headers=a_headers, json={"password": "b-valid"}).status_code == 403
            assert auth_sessions.load_todo_password(student, portal_session_id(a, other)) is None
            assert pool.get(auth_sessions._school_key(student)) == ciphertext

            # A second device can read the same link status. Registration with
            # replace=false is idempotent and does not create another secret.
            b_device = create_portal_access_token(student)
            device_headers = {"Authorization": f"Bearer {b_device}"}
            pool.set(auth_sessions._key(portal_session_id(b_device, student)), f"portal:{student}")
            assert client.get(endpoint, headers=device_headers).json() == {"linked": True}
            assert client.put(endpoint, headers=device_headers, json={"password": "different"}).json() == {"linked": True}
            assert pool.get(auth_sessions._school_key(student)) == ciphertext
            assert logins == [student, other]
    finally:
        with documents.sync_pool.connection() as conn:
            conn.execute("DELETE FROM users WHERE student_id=%s", (other,))
