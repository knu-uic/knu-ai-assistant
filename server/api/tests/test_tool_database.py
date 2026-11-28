"""MCP pagination and attachment detail against the isolated asset-test database."""
from uuid import uuid4
from datetime import datetime, timedelta, timezone
from concurrent.futures import ThreadPoolExecutor
from contextlib import nullcontext
from threading import Event
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock

import psycopg
import pytest
from fastapi.testclient import TestClient
import pymupdf

from api.deps import create_portal_access_token
from api.main import app
from db import documents
from test_database_assets import database
from test_mcp import _notice_lookup_args
from test_mcp import _tool_call


@pytest.fixture(autouse=True)
def disconnected_school_sessions(monkeypatch):
    from interfaces.mcp import server

    monkeypatch.setattr(server, "refresh_todo_source", AsyncMock(return_value="needs_reconnect"))


def test_real_notice_pagination_keeps_ties_stable_and_detail_includes_attachment(database, monkeypatch):
    from interfaces.mcp import server
    monkeypatch.setattr(server, 'MCP_AUTH_TOKEN', 'unit-mcp-token')
    dsn, sid, _, _ = database
    topic = 'pagination-' + uuid4().hex
    with psycopg.connect(dsn) as conn:
        category = conn.execute('SELECT category_id FROM category ORDER BY category_id LIMIT 1').fetchone()[0]
        ids = [conn.execute("""INSERT INTO content(source_id,content_type,url,title,category_id,content,posted_at)
                VALUES (%s,'notice',%s,%s,%s,'실제 원문','2026-10-14') RETURNING content_id""",
                (sid, f'https://example.test/{topic}/{i}', f'{topic} {i}', category)).fetchone()[0] for i in range(45)]
    with pymupdf.open() as doc:
        doc.new_page(); doc.new_page()
        raw = doc.tobytes()
    documents.insert_assets(ids[-1], [{'kind': 'attachment_pdf', 'filename': '안내.pdf', 'raw_bytes': raw,
                                       'source_url': 'https://example.test/guide.pdf'}])
    with TestClient(app) as client:
        filters = {'keywords': [topic], 'time_scope': 'all'}
        first = _tool_call(client, 'unit-mcp-token', 'knu_documents_lookup', _notice_lookup_args(filters))
        second = _tool_call(client, 'unit-mcp-token', 'knu_documents_lookup', _notice_lookup_args({**filters, 'offset': first['next_offset']}))
        response = client.post('/api/document-data/read', json={
            'document_ref': f'knu:document:{ids[-1]}', 'scope': 'document',
        })
        assert response.status_code == 200, response.text
        detail = response.json()
    assert first['total'] == second['total'] == 45
    assert [row['id'] for row in first['items'] + second['items']] == list(reversed(ids))
    assert second['next_offset'] is None
    assert detail['status'] == 'complete' and detail['content'] == '실제 원문'
    assert 'truncated' not in detail
    attachment = detail['attachments'][0]
    assert attachment['filename'] == '안내.pdf' and attachment['page_count'] == 2
    assert attachment['page_lookup_supported'] and attachment['attachment_id'] > 0
    assert attachment['download_url'].endswith('/content')


def test_real_lms_pagination_keeps_student_scope_and_tied_rows(database, monkeypatch):
    from db import lms, users
    from interfaces.mcp import server
    monkeypatch.setattr(server, 'MCP_AUTH_TOKEN', None)
    monkeypatch.setattr(lms, 'sync_pool', documents.sync_pool)
    monkeypatch.setattr(users, 'sync_pool', documents.sync_pool)
    dsn = database[0]
    student, other = 'paging-' + uuid4().hex[:10], 'paging-' + uuid4().hex[:10]
    try:
        with psycopg.connect(dsn) as conn:
            conn.execute("INSERT INTO users(student_id,name) VALUES (%s,'페이지 시험'),(%s,'다른 학생')", (student, other))
            conn.execute("""INSERT INTO lms_courses(student_id, course_id, course_name)
                VALUES (%s,7,'자료구조'),(%s,8,'다른 학생 과목')""", (student, other))
            ids = [conn.execute("""INSERT INTO lms_tasks(student_id,task_type,title,source,external_id,course_name,
                    due_date,created_at,is_done) VALUES (%s,'assignment',%s,'canvas',%s,'자료구조',
                    '2026-10-20','2026-10-14',false) RETURNING id""",
                    (student, f'과제 {i}', str(i))).fetchone()[0] for i in range(140)]
            conn.execute("""INSERT INTO lms_tasks(student_id,task_type,title,source,external_id,course_name)
                    VALUES (%s,'assignment','다른 학생 과제','canvas','foreign','자료구조')""", (other,))
        token = create_portal_access_token(student)
        with TestClient(app) as client:
            first = _tool_call(client, token, 'knu_tasks_list', {'course_name': '자료'})
            second = _tool_call(client, token, 'knu_tasks_list', {'course_name': '자료', 'offset': first['next_offset']})
            profile = _tool_call(client, token, 'knu_student_data_get', {'section': 'profile'})
            courses = _tool_call(client, token, 'knu_student_data_get', {'section': 'courses'})
        assert first['total'] == second['total'] == 140
        assert [row['id'] for row in first['tasks'] + second['tasks']] == ids
        assert second['next_offset'] is None
        assert profile['data']['student_id'] == student
        assert courses == {'status': 'ok', 'section': 'courses',
                           'data': [{'course_id': 7, 'course_name': '자료구조'}]}
    finally:
        with psycopg.connect(dsn) as conn:
            conn.execute('DELETE FROM users WHERE student_id=ANY(%s)', ([student, other],))


def test_app_todo_snapshot_is_account_scoped_and_stale_writes_cannot_restore_old_items(database, monkeypatch):
    from db import lms, users
    from interfaces.http.shared import me
    from interfaces.mcp import server

    monkeypatch.setattr(server, "MCP_AUTH_TOKEN", None)
    monkeypatch.setattr(lms, "sync_pool", documents.sync_pool)
    monkeypatch.setattr(users, "sync_pool", documents.sync_pool)
    student, other = ["2098" + str(uuid4().int % 10**10).zfill(10) for _ in range(2)]
    monkeypatch.setattr(me, "portal_student_id", lambda _: student)
    now = int(datetime.now(timezone.utc).timestamp() * 1000)
    data = {"student_id": student, "name": "시험", "major": "컴퓨터공학과", "year": 1}

    def item(key, kind, deadline, submitted=False):
        return {"key": key, "task_type": kind, "title": key, "course_id": 7, "course_name": "자료구조",
                "deadline_at": deadline, "is_done": submitted, "is_submitted": submitted}

    rows = [item("마감 과제", "assignment", now - 60_000),
            item("리포트", "report", now + 60_000, True),
            item("강의", "lecture", now + 100_000)]
    dsn = database[0]
    with psycopg.connect(dsn) as conn:
        conn.execute("INSERT INTO users(student_id,name) VALUES (%s,'시험'),(%s,'다른 학생')", (student, other))
    try:
        token, other_token = create_portal_access_token(student), create_portal_access_token(other)
        with TestClient(app) as client:
            def upload(timestamp, **extra):
                response = client.put("/api/me/portal/device-data", json={**data, "synced_at": timestamp, **extra})
                assert response.status_code == 200, response.text

            upload(now, todo_items=rows)
            assert _tool_call(client, other_token, "knu_tasks_list", {})["tasks"] == []
            result = _tool_call(client, token, "knu_tasks_list", {})
            assert result["source"] == "app_todo"
            assert [row["key"] for row in result["tasks"]] == ["리포트", "강의"]
            done = _tool_call(client, token, "knu_tasks_list", {"status": "done", "course_name": "자료"})
            assert [row["key"] for row in done["tasks"]] == ["리포트"]
            upload(now + 1, todo_items=[])
            upload(now, todo_items=rows)
            upload(now + 2)  # Older clients omit the app list.
            empty = _tool_call(client, token, "knu_tasks_list", {})
            assert (empty["source"], empty["synced_at"], empty["tasks"]) == ("app_todo", now + 1, [])
    finally:
        with psycopg.connect(dsn) as conn:
            conn.execute("DELETE FROM users WHERE student_id=ANY(%s)", ([student, other],))


@pytest.mark.parametrize("newest", ["web", "app"])
def test_web_and_app_publish_only_newest_lms_and_keep_portal_reports(database, monkeypatch, tmp_path, newest):
    from db import lms, users
    from interfaces.http.shared import me
    from interfaces.mcp import server
    from sync import lms_sync

    monkeypatch.setattr(server, "MCP_AUTH_TOKEN", None)
    monkeypatch.setattr(lms, "sync_pool", documents.sync_pool)
    monkeypatch.setattr(users, "sync_pool", documents.sync_pool)
    student = "2098" + str(uuid4().int % 10**10).zfill(10)
    monkeypatch.setattr(me, "portal_student_id", lambda _: student)
    dsn = database[0]
    now = datetime.now(timezone.utc)
    first = int(now.timestamp() * 1000) - 120_000
    later = first + 60_000
    deadline = now + timedelta(days=2)
    course = {"course_id": 7, "course_name": "자료구조"}
    past_course = {"course_id": 6, "course_name": "이전 학기 과목"}
    with psycopg.connect(dsn) as conn:
        conn.execute("INSERT INTO users(student_id,name) VALUES (%s,'시험')", (student,))
    token = create_portal_access_token(student)

    web_reading = Event()
    let_web_finish = Event()
    web_observed = later if newest == "web" else first
    monkeypatch.setattr(lms_sync, "time", SimpleNamespace(time_ns=lambda: web_observed * 1_000_000))
    monkeypatch.setattr(lms_sync, "sync_playwright", lambda: nullcontext(None))
    course_pages = []
    fail_second_page = False

    def course_page(target):
        course_pages.append(target)
        if "page=2" in target:
            if fail_second_page:
                return SimpleNamespace(ok=False, status=502)
            return SimpleNamespace(ok=True, headers={}, json=lambda: [{"id": 8, "name": "두 번째 페이지 과목"}])
        link = '<https://knulms.kongju.ac.kr/api/v1/courses?page=2>; rel="next"'
        return SimpleNamespace(ok=True, headers={"link": link}, json=lambda: [{"id": 7, "name": "자료구조"}])

    request = MagicMock()
    request.get.side_effect = course_page
    monkeypatch.setattr(lms_sync, "_request_context", lambda *_: request)
    monkeypatch.setattr(lms_sync, "_learningx_session", lambda *_: None)
    monkeypatch.setattr(lms_sync, "_get_json_doseq", lambda *_: [])

    def school_data(_request, path, _params=None):
        if path == "/api/v1/users/self/profile":
            return {"login_id": student}
        if path == "/api/v1/users/self/favorites/courses":
            return [{"id": 7, "name": "자료구조"}, {"id": 6, "name": past_course["course_name"]}]
        if path == "/api/v1/planner/items":
            web_reading.set()
            if not let_web_finish.wait(10):
                raise AssertionError("Web collection did not receive a release signal")
            return [{"plannable_type": "assignment", "plannable_id": 12, "course_id": 7,
                     "title": "웹 과제", "submissions": {"submitted": newest == "web"},
                     "plannable": {"due_at": deadline.isoformat()}}]
        return []

    monkeypatch.setattr(lms_sync, "_get_json", school_data)

    def upload(client, observed, saved_at, title, submitted=False, report_submitted=False, include_past=False):
        task = {"id": -12, "external_id": "assignment:12", "task_type": "assignment",
                "title": title, "course_name": course["course_name"], "due_date": deadline.date().isoformat(),
                "is_done": submitted}
        ai_task = {"key": "lms:-12", "task_type": "assignment", "title": title, **course,
                   "deadline_at": int(deadline.timestamp() * 1000), "is_submitted": submitted, "is_done": submitted}
        report = {"key": "portal:7:5", "task_type": "report", "title": "포털 리포트", **course,
                  "deadline_at": int((deadline + timedelta(days=1)).timestamp() * 1000),
                  "is_submitted": report_submitted, "is_done": report_submitted}
        headers = {"X-KNU-LMS-Observed-At": str(observed)} if observed is not None else {}
        courses = [course, past_course] if include_past else [course]
        response = client.put("/api/me/portal/device-data", headers=headers, json={
            "student_id": student, "name": "시험", "major": "컴퓨터공학과", "year": 1, "synced_at": saved_at,
            "lms": {"courses": courses, "tasks": [task], "favorite_courses": [item["course_name"] for item in courses]},
            "todo_items": [ai_task, report],
        })
        assert response.status_code == 200, response.text

    try:
        with TestClient(app) as client, ThreadPoolExecutor(max_workers=1) as pool:
            upload(client, first - 1, first - 1, "앱 초기 과제", include_past=True)
            web = pool.submit(lms_sync.run_lms_sync, student, state_path=tmp_path / "unused.json")
            try:
                assert web_reading.wait(10)
                assert client.get("/api/me/lms/tasks").json()["tasks"][0]["title"] == "앱 초기 과제"
                assert {item["course_id"] for item in client.get("/api/me/lms/courses").json()["courses"]} == {6, 7}
                if newest == "app":
                    upload(client, later, later, "앱 최신 과제", submitted=True)
            finally:
                let_web_finish.set()
            assert web.result(timeout=15)["saved"] is (newest == "web")
            if newest == "web":
                # A report was updated locally after the web sync, alongside an older LMS read.
                upload(client, first, later + 1, "앱 오래된 과제", report_submitted=True)
                upload(client, None, later + 2, "버전 없는 앱 과제", report_submitted=True)
            else:
                upload(client, later, later - 1, "이전 앱 저장본")

            result = _tool_call(client, token, "knu_tasks_list", {})
            title = "웹 과제" if newest == "web" else "앱 최신 과제"
            assert result["source"] == ("web_lms" if newest == "web" else "app_todo")
            assert [item["title"] for item in result["tasks"]] == [title, "포털 리포트"]
            assert [item["is_submitted"] for item in result["tasks"]] == [True, newest == "web"]
            web_rows = client.get("/api/me/lms/tasks").json()["tasks"]
            assert [(row["title"], row["is_done"]) for row in web_rows] == [(title, True)]
            detail = client.get("/api/me/lms/courses").json()["courses"]
            assert {row["course_id"] for row in detail} == ({7, 8} if newest == "web" else {7})
            assert "enrollment_state=active" in course_pages[0]
            assert course_pages[1] == "/api/v1/courses?page=2"
            assert client.get("/api/me").json()["favorite_courses"] == [course["course_name"]]
            if newest == "web":
                fail_second_page = True
                with pytest.raises(RuntimeError, match="활성 과목을 가져오지 못했습니다"):
                    lms_sync.run_lms_sync(student, state_path=tmp_path / "unused.json")
                assert client.get("/api/me/lms/courses").json()["courses"] == detail
    finally:
        with psycopg.connect(dsn) as conn:
            conn.execute("DELETE FROM users WHERE student_id=%s", (student,))


def test_real_notice_multiple_filters_counts_once_and_defaults_to_all_grades(database, monkeypatch):
    from db import hybrid_search, users
    from interfaces.mcp import server
    from notice_deadlines import notice_today
    from test_notice_filters import COMPOSITE_FILTERS
    monkeypatch.setattr(server, 'MCP_AUTH_TOKEN', None)
    monkeypatch.setattr(users, 'sync_pool', documents.sync_pool)
    monkeypatch.setattr(hybrid_search, 'sync_pool', documents.sync_pool)
    dsn = database[0]
    student = 'filter-' + uuid4().hex[:10]
    topic = 'multi-filter-' + uuid4().hex
    today = notice_today()
    included, all_grades, own_department = set(), set(), set()

    try:
        with psycopg.connect(dsn) as conn:
            conn.execute("INSERT INTO users(student_id,name,major,year) VALUES (%s,'복수 조건 시험','컴퓨터공학과',1)", (student,))
            categories = dict(conn.execute('SELECT name,category_id FROM category').fetchall())
            sources = {department: conn.execute("INSERT INTO source(code,name,kind,department) VALUES (%s,%s,'notice',%s) RETURNING source_id",
                ('filter-' + department, department, department)).fetchone()[0]
                for department in ['컴퓨터공학과', '경영학과', '공통', '다른학과']}
            # content_type follows source.kind in the normalized schema.
            sources['학사정보'] = conn.execute("INSERT INTO source(code,name,kind,department) VALUES ('filter-academic','학사정보','academic','공통') RETURNING source_id").fetchone()[0]

            def notice(label, department, category, grades=(), targets=(), *, period='open', kind='application',
                       archived=False, content_type='notice', expected=False, all_only=False):
                cid = conn.execute("""INSERT INTO content(source_id,content_type,url,title,category_id,content,posted_at,archived_at)
                    VALUES (%s,%s,%s,%s,%s,'실제 조건 조회 원문',%s,%s) RETURNING content_id""",
                    (sources[department], content_type, f'https://example.test/{topic}/{label}', f'{topic} {label}',
                     categories[category], today, today if archived else None)).fetchone()[0]
                if content_type != 'notice':
                    return cid
                for target_kind, values in [('grade', grades), ('department', targets)]:
                    for index, value in enumerate(values):
                        conn.execute("INSERT INTO notice_target(notice_id,kind,value,source_text,order_idx) VALUES (%s,%s,%s,%s,%s)",
                                     (cid, target_kind, str(value), str(value), index))
                start, end = today - timedelta(days=1), today + timedelta(days=1)
                if period == 'closed': start, end = today - timedelta(days=2), today - timedelta(days=1)
                if period == 'upcoming': start, end = today + timedelta(days=1), today + timedelta(days=2)
                if period == 'start_unknown': start = None
                if period == 'end_unknown': end = None
                if period == 'today': start = end = today
                conn.execute("INSERT INTO notice_period(notice_id,kind,starts_on,ends_on,source_text) VALUES (%s,%s,%s,%s,'시험 접수 기간')", (cid, kind, start, end))
                if expected:
                    included.add(cid)
                if expected or all_only:
                    all_grades.add(cid)
                    if department != '경영학과': own_department.add(cid)
                return cid

            notice('컴공 장학 3', '컴퓨터공학과', '장학', ['3학년'], kind='document_submission', expected=True)
            notice('경영 취업 4', '경영학과', '취업(진로)', ['4'], kind='registration', expected=True)
            notice('공통 복수 대상', '공통', '장학', ['3', '4학년'], ['경영학과', '컴퓨터공학과'], expected=True)
            notice('공통 대상 제한 없음', '공통', '장학', expected=True)
            notice('컴공 1학년', '컴퓨터공학과', '취업(진로)', ['1학년'], all_only=True)
            notice('경영 2학년', '경영학과', '장학', ['2'], all_only=True)
            other_target_id = notice('공통 다른 학과 대상', '공통', '취업(진로)', ['3'], ['다른학과'])
            notice('다른 학과 게시판', '다른학과', '장학', ['3'])
            notice('다른 분류', '컴퓨터공학과', '일반(기타)', ['3'])
            notice('마감', '컴퓨터공학과', '장학', ['3'], period='closed')
            notice('예정', '경영학과', '취업(진로)', ['4'], period='upcoming')
            notice('과거 보관', '컴퓨터공학과', '장학', ['3'], archived=True)
            notice('학사정보', '학사정보', '장학', ['4'], content_type='academic')
            event_id = notice('행사 기간만 존재', '컴퓨터공학과', '취업(진로)', ['3'], kind='event')
            payment_id = notice('납부 기간만 존재', '경영학과', '장학', ['4'], kind='payment', period='today')
            notice('끝난 행사', '컴퓨터공학과', '취업(진로)', ['3'], kind='event', period='closed')
            notice('시작 전 행사', '컴퓨터공학과', '취업(진로)', ['3'], kind='event', period='upcoming')
            notice('시작 미기재', '공통', '장학', ['3'], period='start_unknown', expected=True)
            undated_id = notice('종료 미기재', '경영학과', '취업(진로)', ['4'], period='end_unknown')
            notice('당일 접수', '컴퓨터공학과', '취업(진로)', ['3'], period='today', expected=True)

        token = create_portal_access_token(student)
        with TestClient(app) as client:
            filters = {**COMPOSITE_FILTERS, 'keywords': [topic], 'limit': 2}
            first = _tool_call(client, token, 'knu_documents_lookup', _notice_lookup_args(filters))
            rows = list(first['items'])
            page = first
            while page['next_offset'] is not None:
                page = _tool_call(client, token, 'knu_documents_lookup', _notice_lookup_args({**filters, 'offset': page['next_offset']}))
                assert page['total'] == first['total']
                rows.extend(page['items'])
            no_grades = {k: v for k, v in filters.items() if k not in {'grades', 'limit'}}
            default = _tool_call(client, token, 'knu_documents_lookup', _notice_lookup_args(no_grades))
            empty = _tool_call(client, token, 'knu_documents_lookup', _notice_lookup_args({**no_grades, 'grades': []}))
            own = _tool_call(client, token, 'knu_documents_lookup', _notice_lookup_args({k: v for k, v in no_grades.items() if k != 'departments'}))
            business = _tool_call(client, token, 'knu_documents_lookup', _notice_lookup_args({
                'departments': ['경영학과'], 'grades': [4], 'categories': ['취업(진로)'], 'status': 'open', 'keywords': [topic]}))
            active = _tool_call(client, token, 'knu_documents_lookup', _notice_lookup_args({
                'content_type': 'notice', **filters, 'status': 'in_progress',
            }))
            response = client.get('/api/notices', params={
                'q': topic, 'notice_scope': 'all', 'status': 'open', 'page': 1, 'sort': 'default',
                'departments': COMPOSITE_FILTERS['departments'], 'categories': COMPOSITE_FILTERS['categories'],
            })
            assert response.status_code == 200, response.text
            mobile_results = {row['content_id']: row for row in response.json()['notices']}

        assert first['total'] == len(included) == 6
        assert len(rows) == len({row['id'] for row in rows}) == 6
        assert {row['id'] for row in rows} == included
        assert first['returned'] == 2 and first['next_offset'] == 2
        assert first['personalization']['profile_grade'] == 1
        assert default['total'] == empty['total'] == len(all_grades) == 8
        assert {row['id'] for row in default['items']} == {row['id'] for row in empty['items']} == all_grades
        assert default['filters']['grade_scope'] == 'all'
        assert own['total'] == len(own_department) == 6
        assert {row['id'] for row in own['items']} == own_department
        assert business['total'] == 1
        assert all(row['department'] == '경영학과' for row in business['items'])
        assert active['total'] == 2 and {row['id'] for row in active['items']} == {event_id, payment_id}
        assert set(mobile_results) == all_grades | {event_id, payment_id, undated_id, other_target_id}
        assert mobile_results[event_id]['deadline_label'] == 'D-1'
        assert mobile_results[payment_id]['deadline_label'] == '오늘 마감'

        for status, expected in (('open', included), ('in_progress', {event_id, payment_id})):
            hits, total = hybrid_search.search_keyword_documents(
                [topic], content_type='notice', **{**COMPOSITE_FILTERS, 'status': status},
            )
            assert total == len(expected)
            assert {row['content_id'] for row in hits} == expected
    finally:
        with psycopg.connect(dsn) as conn:
            conn.execute('DELETE FROM users WHERE student_id=%s', (student,))
