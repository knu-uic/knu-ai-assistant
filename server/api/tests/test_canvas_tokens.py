import json

import pytest
from fastapi.testclient import TestClient

from api import sessions
from api.deps import create_portal_access_token
from api.main import app
from sync import device_identity


STUDENT = "20260001"
OTHER_STUDENT = "20260002"


class MemoryRedis:
    def __init__(self):
        self.values = {}
        self.on_watch = None

    def __enter__(self):
        return self

    def __exit__(self, *_):
        pass

    def get(self, key):
        return self.values.get(key)

    def set(self, key, value):
        self.values[key] = value.encode()

    def delete(self, key):
        self.values.pop(key, None)

    def pipeline(self):
        return self

    def watch(self, key):
        if self.on_watch:
            callback, self.on_watch = self.on_watch, None
            callback(key)

    def multi(self):
        pass

    def execute(self):
        pass


@pytest.fixture
def canvas(monkeypatch):
    cache = MemoryRedis()
    owners = {"old": STUDENT, "new": STUDENT, "other": OTHER_STUDENT}

    def verify(student, token):
        if owners.get(token) != student:
            raise device_identity.SchoolSessionRejected()
        return {"name": "테스트 학생"}

    monkeypatch.setattr(sessions, "_client", lambda: cache)
    monkeypatch.setattr(sessions, "load_session", lambda _: None)
    monkeypatch.setattr(device_identity, "verify_canvas_token", verify)
    return cache, owners


def token(value, issued):
    return {"token": value, "issued_at": issued}


def test_sync_chooses_newest_valid_token_for_the_same_student(canvas):
    cache, owners = canvas
    old = token("old", 10)
    new = token("new", 20)
    assert sessions.sync_canvas_token(STUDENT, old) == old
    assert sessions.sync_canvas_token(STUDENT, None) == old
    assert sessions.sync_canvas_token(STUDENT, new) == new
    assert sessions.sync_canvas_token(STUDENT, old) == new
    assert sessions.sync_canvas_token(STUDENT, token("other", 30)) == new
    assert sessions.sync_canvas_token(OTHER_STUDENT, None) is None
    del owners["new"]
    assert sessions.sync_canvas_token(STUDENT, old) == old
    assert sessions.load_canvas_token(STUDENT) == old
    assert b'"token"' not in cache.get(f"canvas-token:{STUDENT}")


def test_sync_rechecks_a_concurrent_newer_registration(canvas):
    cache, _ = canvas
    newest = token("new", 20)
    cache.on_watch = lambda key: cache.set(key, sessions.encrypt_secret(json.dumps(newest)))
    assert sessions.sync_canvas_token(STUDENT, token("old", 10)) == newest
    assert sessions.load_canvas_token(STUDENT) == newest


def test_restore_imports_legacy_student_token_without_inventing_an_issue_date(canvas, monkeypatch):
    monkeypatch.setattr(sessions, "load_session", lambda key: {"canvas_token": "old"} if key == f"portal:{STUDENT}" else None)
    assert sessions.sync_canvas_token(STUDENT, None) == token("old", 0)
    assert sessions.sync_canvas_token(STUDENT, token("old", 30)) == token("old", 0)


@pytest.mark.real_auth
def test_canvas_login_and_restore_verify_account_and_never_cache_the_secret(canvas, monkeypatch):
    import db.users

    monkeypatch.setattr(db.users, "get_user", lambda student: {"student_id": student})
    with TestClient(app) as client:
        invalid = client.post("/api/auth/canvas-login", json={"student_id": OTHER_STUDENT, "credential": token("new", 20)})
        assert invalid.status_code == 401
        login = client.post("/api/auth/canvas-login", json={"student_id": STUDENT, "credential": token("new", 20)})
        assert login.status_code == 200
        auth = {"Authorization": f"Bearer {login.json()['access_token']}"}
        saved = client.put("/api/auth/canvas-token", headers=auth, json={"credential": token("new", 20)})
        assert saved.json() == {"credential": token("new", 20)}
        assert saved.headers["cache-control"] == "no-store"
        assert client.put("/api/auth/canvas-token", json={}).status_code == 401
        other = {"Authorization": f"Bearer {create_portal_access_token(OTHER_STUDENT)}"}
        assert client.put("/api/auth/canvas-token", headers=other, json={}).json() == {"credential": None}


def test_ai_worker_prefers_the_synced_canvas_token_without_a_school_cookie(canvas, monkeypatch):
    from sync import lms_sync
    from sync.common import canvas_token_path
    from workers import arq_worker

    sessions.sync_canvas_token(STUDENT, token("new", 20))
    attempts = []

    def sync(student, *, state_path, require_linked_student):
        attempts.append(student)
        assert require_linked_student
        assert canvas_token_path(state_path).read_text() == "new"
        assert not state_path.exists()

    monkeypatch.setattr(lms_sync, "run_lms_sync", sync)
    assert arq_worker._refresh_lms_todo(STUDENT) == "completed"
    assert attempts == [STUDENT]
