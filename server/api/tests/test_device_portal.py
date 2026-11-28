from unittest.mock import MagicMock

import pytest
from fastapi.testclient import TestClient

from api.main import app
from interfaces.http.schemas.device_portal import DevicePortalData


def payload():
    return {
        "student_id": "20260001", "name": "시험 학생", "major": "컴퓨터공학과", "year": 1,
        "synced_at": 1000,
        "timetable": [{"frame_url": "https://knuis-s.kongju.ac.kr/run.jsp", "frame_name": "WHHSKV0580",
            "rows": [["교시", "월요일"], ["1교시", "자료구조"]]}],
        "cumulative_grades": {"frame_url": "https://knuis-s.kongju.ac.kr/run.jsp", "grids": {
            "G1": {"title": "성적", "columns": ["과목명", "학점"], "rows": [["자료구조", "3"]]}}},
        "graduation_credits": {"졸업학점계": {"기준": "130", "취득": "18"}},
    }


def setup_account(monkeypatch, sid="20260001", exists=True):
    import interfaces.http.shared.me as module
    monkeypatch.setattr(module, "portal_student_id", lambda _: sid)
    monkeypatch.setattr(module, "get_user", lambda _: {"name": "시험 학생", "timetable": [{}]})
    monkeypatch.setattr(module, "get_lms_courses", lambda _: [])
    save = MagicMock(return_value=exists)
    monkeypatch.setattr(module, "save_device_portal_data", save)
    return save


def test_upload_is_bound_to_authenticated_student_and_keeps_shape(monkeypatch):
    save = setup_account(monkeypatch)
    body = payload()
    with TestClient(app) as client:
        response = client.put("/api/me/portal/device-data", json=body)
    assert response.status_code == 200
    assert response.json()["student_id"] == body["student_id"]
    sid, saved = save.call_args.args
    assert sid == body["student_id"]
    assert saved["timetable"] == body["timetable"]
    assert saved["cumulative_grades"] == body["cumulative_grades"]


@pytest.mark.parametrize("sid", [None, "20269999"])
def test_upload_cannot_write_to_another_student(monkeypatch, sid):
    save = setup_account(monkeypatch, sid)
    with TestClient(app) as client:
        assert client.put("/api/me/portal/device-data", json=payload()).status_code == 403
    save.assert_not_called()


def test_upload_does_not_recreate_deleted_account(monkeypatch):
    save = setup_account(monkeypatch, exists=False)
    with TestClient(app) as client:
        assert client.put("/api/me/portal/device-data", json=payload()).status_code == 401
    save.assert_called_once()


@pytest.mark.parametrize("mutation", [
    lambda d: d["cumulative_grades"]["grids"]["G1"]["rows"].append(["missing column"]),
    lambda d: d["timetable"][0].update(frame_url="https://kongju.ac.kr.evil.example/run.jsp"),
    lambda d: d.update(password="must-not-be-uploaded"),
    lambda d: d.update(graduation_credits={"x": ["not a category"]}),
])
def test_rejects_malformed_or_unexpected_payload(monkeypatch, mutation):
    save = setup_account(monkeypatch)
    body = payload(); mutation(body)
    with TestClient(app) as client:
        assert client.put("/api/me/portal/device-data", json=body).status_code == 422
    save.assert_not_called()


def test_database_update_never_inserts_or_overwrites_missing_sections(monkeypatch):
    import db.users as users
    conn = MagicMock()
    conn.execute.return_value.fetchone.return_value = ("20260001",)
    pool = MagicMock()
    pool.connection.return_value.__enter__.return_value = conn
    monkeypatch.setattr(users, "sync_pool", pool)
    assert users.save_device_portal_data("20260001", payload())
    sql, parameters = conn.execute.call_args.args
    assert "INSERT" not in sql.upper()
    assert "COALESCE" in sql.upper()
    assert parameters[-1] == "20260001"
    assert parameters[4] is None  # Missing distribution is preserved, not deleted.
