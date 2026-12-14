import asyncio
import os
from concurrent.futures import ThreadPoolExecutor
from uuid import uuid4

import psycopg
import pytest
from fastapi.testclient import TestClient
from psycopg_pool import ConnectionPool

from api import academic_events as events
from db import academic, users
from interfaces.http.client import academic as routes


def credits(label):
    return {"졸업학점계": {"취득": label}}


@pytest.fixture
def academic_database(monkeypatch):
    url = os.getenv("KNU_ACADEMIC_TEST_DATABASE_URL")
    if not url:
        pytest.skip("KNU_ACADEMIC_TEST_DATABASE_URL: dedicated migrated PostgreSQL required")
    student = "2099" + str(uuid4().int % 10**12).zfill(12)
    with ConnectionPool(url, min_size=0, max_size=4) as pool:
        monkeypatch.setattr(academic, "sync_pool", pool)
        monkeypatch.setattr(users, "sync_pool", pool)
        monkeypatch.setattr(events, "DB_URL", url)
        with pool.connection() as conn:
            conn.execute("INSERT INTO users (student_id, name) VALUES (%s, '시험 학생')", (student,))
        try:
            yield student, url
        finally:
            with pool.connection() as conn:
                conn.execute("DELETE FROM users WHERE student_id=%s", (student,))


def test_academic_upload_validates_observation_times_and_account(monkeypatch):
    from api.main import app

    student = "20990001"
    monkeypatch.setitem(app.dependency_overrides, routes.student_account, lambda: student)
    seen = []

    def save(student_id, values, observed):
        seen.append((student_id, values, observed))
        return {"values": values, "observed_at": observed, "processed": list(observed)}

    monkeypatch.setattr(routes, "save_academic", save)
    client = TestClient(app)
    body = {"values": {"graduation_credits": credits("18")}, "observed_at": {"graduation_credits": 100}}
    assert client.put("/api/me/academic", json={**body, "student_id": "20990002"}).status_code == 422
    assert client.put("/api/me/academic", json={**body, "observed_at": {}}).status_code == 422
    assert client.put("/api/me/academic", json=body).json()["processed"] == ["graduation_credits"]
    assert seen == [(student, body["values"], body["observed_at"])]
    timetable = {
        "frame_url": "https://knuis-s.kongju.ac.kr/View/HAKSA/HH/HHSK/WHHSKV0580.html",
        "frame_name": "WHHSKV0580",
        "rows": [["교시", "월요일"]],
        "term": {"year": 2026, "semester": 4},
    }
    update = {"values": {"timetable": [timetable]}, "observed_at": {"timetable": 101}}
    response = client.put("/api/me/academic", json=update)
    assert response.status_code == 200
    assert response.json()["values"]["timetable"] == [timetable]
    timetable["term"]["semester"] = 5
    assert client.put("/api/me/academic", json=update).status_code == 422



def test_concurrent_observations_merge_by_field_and_legacy_cannot_overwrite(academic_database):
    student, _ = academic_database
    with ThreadPoolExecutor(2) as executor:
        older = executor.submit(academic.save_academic, student, {"graduation_credits": credits("older"), "timetable": []},
                                {"graduation_credits": 100, "timetable": 130})
        newer = executor.submit(academic.save_academic, student, {"graduation_credits": credits("newer")},
                                {"graduation_credits": 200})
        older.result()
        newer.result()
    equal = academic.save_academic(student, {"graduation_credits": credits("different at same time")},
                                   {"graduation_credits": 200})
    assert equal["processed"] == ["graduation_credits"]
    assert equal["values"]["graduation_credits"] == credits("newer")
    assert users.save_device_portal_data(student, {"name": "시험 학생", "major": "학과", "year": 1,
                                                   "graduation_credits": credits("legacy")})
    snapshot = academic.get_academic(student)
    assert snapshot["values"]["graduation_credits"] == credits("newer")
    assert snapshot["values"]["timetable"] == []
    assert snapshot["observed_at"] == {"graduation_credits": 200, "timetable": 130}


def test_change_signal_follows_commit_and_missed_change_remains_readable(academic_database):
    student, url = academic_database

    async def exercise():
        publisher = events.AcademicEvents()
        try:
            async with publisher.subscribe(student) as changes, publisher.subscribe("another-student") as another:
                with psycopg.connect(url) as conn:
                    academic.merge_academic(conn, student, {"graduation_credits": credits("18")}, {"graduation_credits": 100})
                    with pytest.raises(TimeoutError):
                        await asyncio.wait_for(changes.get(), timeout=0.08)
                    conn.commit()
                assert await asyncio.wait_for(changes.get(), timeout=5) is True
                assert another.empty()
            academic.save_academic(student, {"graduation_credits": credits("21")}, {"graduation_credits": 200})
            assert academic.get_academic(student)["values"]["graduation_credits"] == credits("21")
        finally:
            await publisher.close()

    asyncio.run(exercise())
