from datetime import date

import pytest
from fastapi.testclient import TestClient

from api.deps import create_portal_access_token
from api.main import app

DEFAULT_ALERT_FILTER = {"departments": None, "grades": None, "without_keywords": False}


def _patch(monkeypatch, account=None, user=None, courses=None, tasks=None):
    import interfaces.http.shared.me as me_mod

    monkeypatch.setattr(
        me_mod,
        "portal_student_id",
        lambda principal: (account or {}).get("student_id"),
    )
    monkeypatch.setattr(me_mod, "get_user", lambda sid: user)
    monkeypatch.setattr(me_mod, "get_lms_courses", lambda sid: courses or [])
    monkeypatch.setattr(me_mod, "get_lms_tasks", lambda sid, inc=False: tasks or [])


def test_me_unlinked_returns_empty(monkeypatch):
    # 포털 미연결(student_id 링크 없음) → 빈 프로필
    _patch(monkeypatch, account={"student_id": None})
    with TestClient(app) as client:
        r = client.get("/api/me")
    assert r.status_code == 200
    body = r.json()
    assert body["student_id"] is None
    assert body["admission_year"] is None
    assert body["portal_linked"] is False
    assert body["lms_linked"] is False


def test_me_linked_profile(monkeypatch):
    _patch(
        monkeypatch,
        account={"student_id": "202202165"},
        user={
            "name": "이승원",
            "major": "컴퓨터공학과",
            "year": 3,
            "interest_settings": {"revision": 2, "keywords": ["인턴", "장학금"]},
            "timetable": [{"day": "월"}],
            "grade_distribution": None,
        },
        courses=[{"course_id": 1, "course_name": "자료구조"}],
    )
    with TestClient(app) as client:
        r = client.get("/api/me")
    body = r.json()
    assert body["name"] == "이승원"
    assert body["major"] == "컴퓨터공학과"
    assert body["year"] == 3 and body["admission_year"] == 2022
    assert body["interest_settings"] == {
        "revision": 2, "keywords": ["인턴", "장학금"], "categories": [], "alert_filter": DEFAULT_ALERT_FILTER,
    }
    assert body["portal_linked"] is True  # timetable 있음
    assert body["lms_linked"] is True  # course 있음


def test_me_admission_year_available_before_profile_sync(monkeypatch):
    _patch(monkeypatch, account={"student_id": "202200123"})
    with TestClient(app) as client:
        response = client.get("/api/me")
    assert response.status_code == 200
    assert response.json()["admission_year"] == 2022
    assert response.json()["year"] is None


def test_home_uses_etag_before_loading_candidates(monkeypatch):
    import interfaces.http.shared.me as me_mod

    _patch(monkeypatch, account={"student_id": "202200123"}, user={"major": "컴퓨터공학과"})
    me_mod._cached_home_revision.cache_clear()
    monkeypatch.setattr(me_mod, "home_notice_revision", lambda major, hidden: "4:2026-11-24T17:17:58+09:00:65")
    today = date(2026, 12, 9)
    monkeypatch.setattr(me_mod, "notice_today", lambda: today)
    calls = []
    row = ("https://example.test/notice", "공지", "본문", today, None, today, "장학",
           [], [], "code", "source", "notice", "컴퓨터공학과", "요약")
    monkeypatch.setattr(me_mod, "get_documents", lambda **kwargs: calls.append(kwargs) or [row])
    headers = {"Authorization": f"Bearer {create_portal_access_token('202200123')}"}

    with TestClient(app) as client:
        first = client.get("/api/me/home", headers=headers)
        assert first.status_code == 200
        assert first.headers["etag"]
        candidate, = first.json()["candidates"]
        assert candidate["posted_at"] == candidate["end_date"] == today.isoformat()
        second = client.get("/api/me/home", headers={**headers, "If-None-Match": first.headers["etag"]})

    assert second.status_code == 304
    assert len(calls) == 1
    me_mod._cached_home_revision.cache_clear()


@pytest.mark.real_auth
def test_interest_settings_use_session_owner_and_revision(monkeypatch):
    import interfaces.http.shared.me as me_mod

    state = {"202600001": {"revision": 4, "keywords": ["공모전"]}}

    def save(student_id, revision, keywords, categories, alert_filter):
        current = state.get(student_id, {"revision": 0})
        if current["revision"] != revision:
            return None
        state[student_id] = {
            "revision": revision + 1,
            "keywords": keywords,
            "categories": current.get("categories", []) if categories is None else categories,
            "alert_filter": current.get("alert_filter", DEFAULT_ALERT_FILTER) if alert_filter is None else alert_filter,
        }
        return state[student_id]

    monkeypatch.setattr(me_mod, "get_interest_settings", lambda sid: state.get(sid, {"revision": 0, "keywords": []}))
    monkeypatch.setattr(me_mod, "put_interest_settings", save)
    path = "/api/me/interest-settings"
    headers = {"Authorization": f"Bearer {create_portal_access_token('202600002')}"}
    payload = {"revision": 0, "keywords": ["AI  특강", "AI  특강", "과학, 기술"], "categories": ["장학", "장학"],
               "alert_filter": {"departments": ["소프트웨어학과"], "grades": [4, 2], "without_keywords": True}}
    filters = {"departments": ["소프트웨어공학과"], "grades": [2, 4], "without_keywords": True}
    with TestClient(app) as client:
        assert client.get(path).status_code == 401
        assert client.put(path, headers=headers, json={**payload, "account_id": "202600001"}).status_code == 422
        assert client.put(path, headers=headers, json={**payload, "categories": ["전체"]}).status_code == 422
        assert client.put(path, headers=headers, json={**payload, "alert_filter": {"grades": [5]}}).status_code == 422
        response = client.put(path, headers=headers, json=payload)
        assert response.status_code == 200
        assert response.json() == {
            "revision": 1, "keywords": ["AI 특강", "과학, 기술"], "categories": ["장학"], "alert_filter": filters,
        }
        assert client.put(path, headers=headers, json=payload).status_code == 409
        assert client.get(path, headers=headers).json() == response.json()
        keywords = [f"키워드 {i}" for i in range(1, 16)]
        saved = client.put(path, headers=headers, json={"revision": 1, "keywords": keywords})
        assert saved.status_code == 200
        assert saved.json() == {"revision": 2, "keywords": keywords, "categories": ["장학"], "alert_filter": filters}
        blocked = client.put(path, headers=headers, json={"revision": 2, "keywords": [*keywords, "열여섯 번째"]})
        assert blocked.status_code == 422
        assert client.get(path, headers=headers).json() == saved.json()
        cleared = client.put(path, headers=headers, json={"revision": 2, "keywords": [], "categories": [], "alert_filter": {}})
        assert cleared.json() == {"revision": 3, "keywords": [], "categories": [], "alert_filter": DEFAULT_ALERT_FILTER}
    assert state["202600001"] == {"revision": 4, "keywords": ["공모전"]}


def test_me_timetable(monkeypatch):
    _patch(
        monkeypatch,
        account={"student_id": "202202165"},
        user={"timetable": [{"title": "자료구조", "day": "월"}]},
    )
    with TestClient(app) as client:
        r = client.get("/api/me/timetable")
    assert r.json()["timetable"] == [{"title": "자료구조", "day": "월"}]


def test_me_portal_grades(monkeypatch):
    _patch(
        monkeypatch,
        account={"student_id": "202202165"},
        user={
            "grade_distribution": {"grids": {}},
            "cumulative_grades": {"gpa": 4.0},
            "graduation_credits": {"전공": {}},
        },
    )
    with TestClient(app) as client:
        r = client.get("/api/me/portal")
    body = r.json()
    assert body["cumulative_grades"] == {"gpa": 4.0}
    assert body["graduation_credits"] == {"전공": {}}


def test_me_lms_tasks_iso_date(monkeypatch):
    import datetime

    _patch(
        monkeypatch,
        account={"student_id": "202202165"},
        tasks=[{
            "id": 1, "task_type": "assignment", "title": "과제1",
            "course_name": "자료구조", "due_date": datetime.date(2026, 6, 20),
            "progress": None, "url": None, "is_done": False,
        }],
    )
    with TestClient(app) as client:
        r = client.get("/api/me/lms/tasks")
    task = r.json()["tasks"][0]
    assert task["due_date"] == "2026-06-20"  # date → ISO 문자열
    assert task["title"] == "과제1"


def test_me_lms_courses(monkeypatch):
    _patch(
        monkeypatch,
        account={"student_id": "202202165"},
        courses=[{"course_id": 10, "course_name": "운영체제"}],
    )
    with TestClient(app) as client:
        r = client.get("/api/me/lms/courses")
    assert r.json()["courses"] == [{"course_id": 10, "course_name": "운영체제"}]


def test_me_unlinked_lms_empty(monkeypatch):
    _patch(monkeypatch, account=None)  # 계정 자체 없음
    with TestClient(app) as client:
        r = client.get("/api/me/lms/tasks")
    assert r.status_code == 200
    assert r.json()["tasks"] == []
