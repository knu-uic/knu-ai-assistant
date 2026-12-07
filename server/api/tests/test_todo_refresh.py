"""On-demand refresh through the authenticated MCP to-do tool."""

import time
from contextlib import nullcontext
from types import SimpleNamespace
from uuid import uuid4

import anyio
import pytest
from fastapi.testclient import TestClient

from api import sessions, todo_refresh
from api.deps import create_portal_access_token
from api.main import app
from db import documents, lms, users
from interfaces.mcp import server
from sync import portal_reports
from workers import arq_worker
from test_database_assets import database
from test_mcp import _tool_call


def _todo(title, kind):
    return {"key": title, "title": title, "task_type": kind,
            "course_name": "자료구조 01분반", "course_id": 7, "is_done": False}


@pytest.fixture
def student(database, monkeypatch):
    student_id = "2098" + str(uuid4().int % 10**10).zfill(10)
    monkeypatch.setattr(lms, "sync_pool", documents.sync_pool)
    monkeypatch.setattr(users, "sync_pool", documents.sync_pool)
    monkeypatch.setattr(server, "MCP_AUTH_TOKEN", None)
    with documents.sync_pool.connection() as conn:
        conn.execute("INSERT INTO users(student_id, name, favorite_courses) VALUES (%s,'시험','자료구조 1분반')",
                     (student_id,))
    yield student_id
    with documents.sync_pool.connection() as conn:
        conn.execute("DELETE FROM users WHERE student_id=%s", (student_id,))


def test_freshness_expires_at_one_hour(monkeypatch):
    now = 7_200_000
    monkeypatch.setattr(todo_refresh.time, "time_ns", lambda: now * 1_000_000)
    assert todo_refresh.is_fresh(now - 3_599_999)
    assert not todo_refresh.is_fresh(now - 3_600_000)
    assert not todo_refresh.is_fresh(None)


def test_portal_report_board_clicks_visible_system_button(monkeypatch):
    from playwright.sync_api import Error, sync_playwright

    knuis_url = "https://knuis-s.kongju.ac.kr/test-portal"
    portal = """
        <img alt="통합정보시스템" style="display:none">
        <img alt="통합정보시스템" hidden>
        <img id="frmsystem_s.imgsys1" alt="통합정보시스템" width="64" height="64"
             onclick="window.open('https://knuis-s.kongju.ac.kr/test-portal')">
    """
    roster = """
        <script>
            window.L_USER_ID = 'test-student';
            window.L_YYYY = 2026;
            window.L_SHTM = 2;
            window.Page00 = {G1: {Data: {OnCLICK() {}}}};
            window.Webcrea = {
                GetObjectById(id) {
                    return id === 'G1' ? {arrData: {SUBJ_CD: []}} : {MSVDataParser() {}};
                }
            };
        </script>
    """
    monkeypatch.setattr(portal_reports, "open_menu", lambda page, menu, **_: (
        page.url == knuis_url and menu == "1000000086"
    ))
    with sync_playwright() as playwright:
        try:
            browser = playwright.chromium.launch()
        except Error as error:
            if "Executable doesn't exist" in str(error):
                pytest.skip("Playwright Chromium is not installed")
            raise
        try:
            context = browser.new_context()
            context.route(portal_reports.DEFAULT_PORTAL_URL, lambda route: route.fulfill(
                content_type="text/html", body=portal,
            ))
            context.route(knuis_url, lambda route: route.fulfill(
                content_type="text/html",
                body=f'<iframe id="LeftFrame" src="{portal_reports._ECLASS_URL}"></iframe>',
            ))
            context.route(portal_reports._ECLASS_URL, lambda route: route.fulfill(
                content_type="text/html", body=roster,
            ))
            frame, loaded = portal_reports._open_report_board(context, "test-student")
            assert frame.url == portal_reports._ECLASS_URL
            assert loaded == {"student": "test-student", "year": 2026, "term": 2, "courses": []}
        finally:
            browser.close()


@pytest.mark.parametrize("lms_age, report_age, expected_sources", [
    (1, 3_600_001, {"portal_reports"}),
    (1, None, {"portal_reports"}),
    (3_600_001, 1, {"lms"}),
    (None, 1, {"lms"}),
    (1, 1, set()),
    (None, None, {"lms", "portal_reports"}),
])
def test_refreshes_and_persists_only_the_stale_source(student, monkeypatch, lms_age, report_age, expected_sources):
    now = time.time_ns() // 1_000_000
    requested = []
    school_reads = []

    def store_lms(timestamp, title):
        with documents.sync_pool.connection() as conn:
            lms.store_lms_sync(conn, student, timestamp, timestamp, "web_lms", [_todo(title, "assignment")])

    if lms_age is not None:
        store_lms(now - lms_age, "기존 과제")
    if report_age is not None:
        lms.store_portal_reports(student, now - report_age, [_todo("기존 리포트", "report")])

    async def run_worker(student_id, source):
        assert student_id == student
        requested.append(source)
        return await arq_worker.refresh_todo_source({}, student_id, source)

    def read_lms(student_id):
        assert student_id == student
        school_reads.append("lms")
        store_lms(time.time_ns() // 1_000_000, "새 과제")
        return "completed"

    def read_reports(student_id, storage_state):
        assert student_id == student and storage_state == {"cookies": []}
        school_reads.append("portal_reports")
        return []  # An empty response from the source is a successful observation.

    monkeypatch.setattr(server, "refresh_todo_source", run_worker)
    monkeypatch.setattr(arq_worker, "_refresh_lms_todo", read_lms)
    monkeypatch.setattr(sessions, "load_portal_session", lambda _: {"cookies": []})
    monkeypatch.setattr(portal_reports, "read_portal_reports", read_reports)
    token = create_portal_access_token(student)
    with TestClient(app) as client:
        result = _tool_call(client, token, "knu_tasks_list", {})
        repeated = _tool_call(client, token, "knu_tasks_list", {})

    assert set(requested) == set(school_reads) == expected_sources
    assert len(requested) == len(school_reads) == len(expected_sources)
    for source in todo_refresh.TODO_SOURCES:
        assert result["sources"][source]["status"] == ("refreshed" if source in expected_sources else "fresh")
        assert repeated["sources"][source]["status"] == "fresh"
    tasks = {task["title"] for task in result["tasks"]}
    assert tasks == {"새 과제" if "lms" in expected_sources else "기존 과제"} | (
        set() if "portal_reports" in expected_sources else {"기존 리포트"}
    )


def test_reconnect_keeps_stale_reports_and_fresh_lms(student, monkeypatch):
    now = time.time_ns() // 1_000_000
    old = now - 3_600_001
    lms.store_portal_reports(student, old, [_todo("저장된 리포트", "report")])
    with documents.sync_pool.connection() as conn:
        lms.store_lms_sync(conn, student, now, now, "web_lms", [_todo("최신 과제", "assignment")])

    async def run_worker(student_id, source):
        assert source == "portal_reports"
        return await arq_worker.refresh_todo_source({}, student_id, source)

    monkeypatch.setattr(server, "refresh_todo_source", run_worker)
    monkeypatch.setattr(sessions, "load_portal_session", lambda _: None)
    with TestClient(app) as client:
        result = _tool_call(client, create_portal_access_token(student), "knu_tasks_list", {})
    assert result["sources"] == {
        "lms": {"observed_at": now, "status": "fresh"},
        "portal_reports": {"observed_at": old, "status": "needs_reconnect"},
    }
    assert {item["title"] for item in result["tasks"]} == {"저장된 리포트", "최신 과제"}


def test_verified_device_report_read_stays_current_during_lms_refresh(student, monkeypatch):
    now = time.time_ns() // 1_000_000
    old = now - 3_600_001
    from interfaces.http.shared import me

    monkeypatch.setattr(me, "portal_student_id", lambda _: student)
    calls = []

    async def refresh(student_id, source):
        calls.append((student_id, source))
        return "refresh_failed"

    monkeypatch.setattr(server, "refresh_todo_source", refresh)
    with TestClient(app) as client:
        upload = client.put("/api/me/portal/device-data",
                            headers={"X-KNU-LMS-Observed-At": str(old),
                                     "X-KNU-Portal-Reports-Observed-At": str(now)},
                            json={"student_id": student, "name": "시험", "major": "시험학과", "year": 1,
                                  "synced_at": now, "lms": {"courses": [{"course_id": 7, "course_name": "자료구조 01분반"}],
                                  "tasks": [], "favorite_courses": ["자료구조 01분반"]},
                                  "todo_items": [_todo("앱에서 확인한 리포트", "report")]})
        assert upload.status_code == 200, upload.text
        result = _tool_call(client, create_portal_access_token(student), "knu_tasks_list", {})
    assert calls == [(student, "lms")]
    assert result["sources"] == {
        "lms": {"observed_at": old, "status": "refresh_failed"},
        "portal_reports": {"observed_at": now, "status": "fresh"},
    }
    assert [task["title"] for task in result["tasks"]] == ["앱에서 확인한 리포트"]


def test_job_timeout_leaves_the_refresh_queued(monkeypatch):
    class PendingJob:
        def __init__(self, job_id, redis):
            self.job_id = job_id

        async def status(self):
            return todo_refresh.JobStatus.not_found

        async def result_info(self):
            return None

    class Pool:
        async def enqueue_job(self, name, student_id, source, *, _job_id):
            assert (name, student_id, source, _job_id) == (
                "refresh_todo_source", "20260001", "portal_reports", "todo-refresh:portal_reports:20260001",
            )

    async def get_pool():
        return Pool()

    monkeypatch.setattr(todo_refresh, "get_arq_pool", get_pool)
    monkeypatch.setattr(todo_refresh, "Job", PendingJob)
    monkeypatch.setattr(todo_refresh, "_REFRESH_WAIT_SECONDS", 0.01)
    assert anyio.run(todo_refresh.refresh_todo_source, "20260001", "portal_reports") == "refreshing"


def test_lms_refresh_checks_the_account_before_reading_courses(monkeypatch, tmp_path):
    from sync import lms_sync
    from sync.device_identity import SchoolSessionRejected

    monkeypatch.setattr(lms_sync, "ensure_users_schema", lambda: None)
    monkeypatch.setattr(lms_sync, "sync_playwright", lambda: nullcontext(object()))

    def wrong_profile(path, *, max_redirects):
        assert path == "/api/v1/users/self/profile" and max_redirects == 0
        return SimpleNamespace(status=200, ok=True, json=lambda: {"login_id": "20260002"})

    def request_context(playwright, url, state_path, *, allow_global_token):
        assert not allow_global_token
        return SimpleNamespace(get=wrong_profile)

    monkeypatch.setattr(lms_sync, "_request_context", request_context)
    with pytest.raises(SchoolSessionRejected):
        lms_sync.run_lms_sync("20260001", state_path=tmp_path / "unused.json", require_linked_student=True)
