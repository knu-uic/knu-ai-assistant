from unittest.mock import MagicMock

import pytest
from fastapi.testclient import TestClient
from api.main import app
from sync.device_identity import verify_device_identity, SchoolSessionRejected, LMS_PROFILE_URL


def school_response(monkeypatch, data=None, status=200):
    import sync.device_identity as identity
    response = MagicMock(status_code=status)
    response.json.return_value = data
    call = MagicMock(return_value=response)
    monkeypatch.setattr(identity.requests, "get", call)
    return call


def test_school_identity_uses_fixed_tls_endpoint_and_never_follows_redirects(monkeypatch):
    call = school_response(monkeypatch, {"login_id": "20260001", "name": "학생", "integration_id": "internal-identifier"})
    assert verify_device_identity("20260001", "session=fixture")["name"] == "학생"
    args, options = call.call_args
    assert args == (LMS_PROFILE_URL,)
    assert options["allow_redirects"] is False
    assert options.get("verify", True) is True
    assert "password" not in options


@pytest.mark.parametrize("data", [{"login_id": "20269999"}, {}, [], {"login_id": "20269999", "sis_user_id": "20260001"}])
def test_claimed_id_is_never_accepted_without_school_evidence(monkeypatch, data):
    school_response(monkeypatch, data)
    with pytest.raises(SchoolSessionRejected):
        verify_device_identity("20260001", "session=fixture")


@pytest.mark.parametrize("status", [302, 401, 403])
def test_expired_or_redirected_school_session_is_rejected(monkeypatch, status):
    school_response(monkeypatch, status=status)
    with pytest.raises(SchoolSessionRejected):
        verify_device_identity("20260001", "session=fixture")


def test_device_auth_issues_revocable_app_token_without_browser_or_background_sync(monkeypatch):
    import sync.device_identity as identity
    import sync.portal_auth as portal
    import db.users as users
    verify = MagicMock(return_value={"name": "학생"})
    monkeypatch.setattr(identity, "verify_device_identity", verify)
    monkeypatch.setattr(users, "get_user", lambda _: {"name": "기존 학생"})
    monkeypatch.setattr(portal, "authenticate_portal", lambda *_: pytest.fail("Server browser must not authenticate mobile"))
    monkeypatch.setattr(portal, "sync_university_data", lambda *_: pytest.fail("Server must not collect mobile school data"))
    with TestClient(app) as client:
        response = client.post("/api/auth/device-login", json={"student_id": "20260001", "lms_cookie": "session=fixture"})
    assert response.status_code == 200
    assert response.json()["access_token"]
    verify.assert_called_once_with("20260001", "session=fixture")
    assert "fixture" not in response.text


@pytest.mark.parametrize("cookie", ["session=x\r\nHost: evil", "x" * 16385])
def test_invalid_cookie_header_is_rejected_before_request(monkeypatch, cookie):
    call = school_response(monkeypatch, {})
    with TestClient(app) as client:
        assert client.post("/api/auth/device-login", json={"student_id": "20260001", "lms_cookie": cookie}).status_code == 422
    call.assert_not_called()


def test_lms_snapshot_is_saved_with_owner_in_existing_user_transaction(monkeypatch):
    from db.lms import save_device_lms
    conn = MagicMock()
    save_device_lms(conn, "20260001", {"courses": [{"course_id": 7, "course_name": "강의"}],
        "tasks": [{"id": -5, "external_id": "assignment:12", "task_type": "assignment", "title": "과제", "is_done": True}],
        "favorite_courses": ["강의"]})
    assert all("20260001" in c.args[1] for c in conn.execute.call_args_list)
    inserts = [c for c in conn.execute.call_args_list if "INSERT INTO lms_tasks" in c.args[0]]
    assert -5 not in inserts[0].args[1]  # A device ID cannot select a server database row.
    assert "assignment:12" in inserts[0].args[1]
    conn.commit.assert_not_called()  # Caller commits portal and LMS together.
