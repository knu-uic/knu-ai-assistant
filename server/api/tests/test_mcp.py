import asyncio
import datetime
import json
from unittest.mock import AsyncMock

import pytest
from fastapi.testclient import TestClient

from api.deps import create_portal_access_token
from api.main import app


def _mcp_request(client, payload, token=None):
    headers = {
        "Accept": "application/json, text/event-stream",
        "Content-Type": "application/json",
    }
    if token:
        headers["Authorization"] = f"Bearer {token}"
    return client.post("/api/mcp", headers=headers, json=payload)


def _tool_call(client, token, name, arguments):
    result = _tool_call_result(client, token, name, arguments)
    return json.loads(result["content"][0]["text"])


def _notice_lookup_args(filters):
    scope = {key: value for key, value in filters.items()
             if key not in {'content_type', 'include_items', 'limit', 'offset'}}
    paging = {key: filters[key] for key in ('limit', 'offset') if key in filters}
    if filters.get('include_items') is False:
        paging['limit'] = 0
    return {**paging, **({'scope': {'type': 'notice', **scope}} if scope else {})}


def _curriculum_lookup_args(fields):
    paging = {key: value for key, value in fields.items() if key in {'limit', 'offset', 'max_chars'}}
    scope = {key: value for key, value in fields.items() if key not in paging}
    return {**paging, 'scope': {'type':'curriculum', **scope}}


def _tool_call_result(client, token, name, arguments):
    response = _mcp_request(
        client,
        {
            "jsonrpc": "2.0",
            "id": 1,
            "method": "tools/call",
            "params": {"name": name, "arguments": arguments},
        },
        token,
    )
    assert response.status_code == 200
    return response.json()["result"]


@pytest.mark.parametrize(
    ("token", "expected_status"),
    [
        (None, 401),
        ("wrong-mcp-token", 401),
        ("unit-mcp-token", 200),
    ],
)
def test_mcp_accepts_internal_or_user_bearer_token(monkeypatch, token, expected_status):
    import interfaces.mcp.server as mcp_mod

    payload = {
        "jsonrpc": "2.0",
        "id": 1,
        "method": "initialize",
        "params": {
            "protocolVersion": "2025-06-18",
            "capabilities": {},
            "clientInfo": {"name": "test", "version": "1.0"},
        },
    }

    monkeypatch.setattr(mcp_mod, "MCP_AUTH_TOKEN", "unit-mcp-token")
    with TestClient(app) as client:
        response = _mcp_request(client, payload, token)

    assert response.status_code == expected_status


def test_mcp_accepts_portal_login_token_without_static_secret(monkeypatch):
    import interfaces.mcp.server as mcp_mod

    monkeypatch.setattr(mcp_mod, "MCP_AUTH_TOKEN", None)
    token = create_portal_access_token("20260001")
    with TestClient(app) as client:
        response = _mcp_request(
            client,
            {
                "jsonrpc": "2.0",
                "id": 1,
                "method": "initialize",
                "params": {
                    "protocolVersion": "2025-06-18",
                    "capabilities": {},
                    "clientInfo": {"name": "test", "version": "1.0"},
                },
            },
            token,
        )

    assert response.status_code == 200


def test_mcp_rate_limit_is_scoped_to_authenticated_principal(monkeypatch):
    import interfaces.mcp.server as mcp_mod

    seen = []

    def fake_allow(key, limit):
        seen.append((key, limit))
        return len(seen) == 1

    monkeypatch.setattr(mcp_mod, "MCP_AUTH_TOKEN", None)
    monkeypatch.setattr(mcp_mod, "allow_rate_limited_request", fake_allow)
    first_session = create_portal_access_token("20260002")
    second_session = create_portal_access_token("20260002")
    payload = {
        "jsonrpc": "2.0",
        "id": 1,
        "method": "initialize",
        "params": {
            "protocolVersion": "2025-06-18",
            "capabilities": {},
            "clientInfo": {"name": "test", "version": "1.0"},
        },
    }
    with TestClient(app) as client:
        first = _mcp_request(client, payload, first_session)
        limited = _mcp_request(client, payload, second_session)

    assert first.status_code == 200
    assert limited.status_code == 429
    assert limited.headers["retry-after"] == "60"
    assert len({key for key, _ in seen}) == 1
    assert all(limit == mcp_mod.RATE_LIMIT_MCP for _, limit in seen)


def test_mcp_lists_grouped_notice_student_and_counseling_tools(monkeypatch):
    import interfaces.mcp.server as mcp_mod

    monkeypatch.setattr(mcp_mod, "MCP_AUTH_TOKEN", "unit-mcp-token")
    with TestClient(app) as client:
        response = _mcp_request(
            client,
            {"jsonrpc": "2.0", "id": 1, "method": "tools/list", "params": {}},
            "unit-mcp-token",
        )

    assert response.status_code == 200
    tools = response.json()["result"]["tools"]
    assert {tool["name"] for tool in tools} == {
        "knu_documents_lookup",
        "knu_documents_search",
        "knu_student_data_get",
        "knu_tasks_list",
        "knu_prepare_online_counseling",
        "knu_counseling_job_status",
        "knu_submit_online_counseling",
    }
    search = next(tool for tool in tools if tool['name'] == 'knu_documents_search')
    properties = search['inputSchema']['properties']
    assert {'query', 'keywords', 'scope'} <= properties.keys()
    assert not {'content_id', 'table_id'} & properties.keys()
    assert not {'operation', 'arguments'} & properties.keys()
    assert search['annotations']['readOnlyHint'] is True
    assert search['_meta']['com.codmes/tool']['group'] == 'knu'
    assert 'knu' in search['_meta']['com.codmes/tool']['groupDescriptions']


def test_mcp_scopes_unified_search_to_student_and_requested_content_type(monkeypatch):
    import interfaces.mcp.server as m
    calls = []
    monkeypatch.setattr(m, 'MCP_AUTH_TOKEN', 'unit-mcp-token')
    monkeypatch.setattr(m, 'get_user', lambda _: {'major':'컴퓨터공학과','year':3})
    monkeypatch.setattr(m, 'search_documents', lambda query, keywords, **kw: calls.append((query, keywords, kw)) or
                        {'status':'no_results','candidates':[]})
    token = create_portal_access_token('20260003')
    with TestClient(app) as client:
        result = _tool_call(client, token, 'knu_documents_search', {'query':'등록금 나눠 내는 방법',
            'keywords':['등록금'],'scope':{'type':'academic'}})
    assert calls[0][2]['departments']==['컴퓨터공학과']
    assert calls[0][2]['content_type']=='academic'
    assert calls[0][0]=='등록금 나눠 내는 방법' and calls[0][1]==['등록금']
    assert result['personalization']['profile_grade']==3


def test_unified_reader_keeps_long_academic_table_whole(monkeypatch):
    import interfaces.mcp.server as m
    from office_engine.blocks import build, answer_text
    calls=[]
    stored=build([{'kind':'table','table':{'rows':1,'cells':[{'row':0,'column':0,'text':'학사원문 '*1800}]}}])
    table=answer_text(stored['blocks'][0])
    def document(cid):
        url='https://school/9';kind='academic'
        calls.append((cid,url,kind))
        return {'content_id':9,'source_kind':kind,'title':'학사자료','url':url,'summary':None,
                'content':stored['text'],'blocks':stored['blocks'],'figures':[],'attachments':[{'attachment_id':7,'page_count':2}]}
    monkeypatch.setattr(m,'MCP_AUTH_TOKEN','unit-mcp-token')
    monkeypatch.setattr('adapters.knu_documents.get_stored_document',document)
    with TestClient(app) as client:
        response=client.post('/api/document-data/read',json={'document_ref':'knu:document:9'})
        assert response.status_code==200
        result=response.json()
    assert calls==[(9,'https://school/9','academic')]
    assert result['content']==table and result['status']=='complete'
    assert result['next_action'] is None
    assert result['read_order']=='source'
    assert result['attachments'][0]['page_count']==2
    assert result['content_chars']==len(stored['text'])
    assert 'truncated' not in result


def test_detail_has_no_separate_extracted_application_link(monkeypatch):
    import interfaces.mcp.server as m
    from office_engine.blocks import build
    stored=build([{'kind':'text','text':'신청 링크: https://forms.gle/example'}])
    monkeypatch.setattr(m,'MCP_AUTH_TOKEN','unit-mcp-token')
    monkeypatch.setattr('adapters.knu_documents.get_stored_document',lambda *_: {'content_id':9,'source_kind':'notice',
        'title':'공지','url':'https://school/9','summary':None,'content':stored['text'],'blocks':stored['blocks'],'figures':[],'attachments':[]})
    with TestClient(app) as client:
        response=client.post('/api/document-data/read',json={'document_ref':'knu:document:9'})
        assert response.status_code==200
        result=response.json()
    assert 'application_url' not in result
    assert 'https://forms.gle/example' in result['content']


def test_mcp_student_tools_use_authenticated_students_own_data(monkeypatch):
    import interfaces.mcp.server as mcp_mod

    seen = []
    monkeypatch.setattr(mcp_mod, "MCP_AUTH_TOKEN", None)
    monkeypatch.setattr(
        mcp_mod,
        "get_user",
        lambda student_id: {
            "student_id": student_id,
            "name": "테스트 학생",
            "major": "컴퓨터공학과",
            "year": 3,
            "cumulative_grades": {"gpa": 4.0},
        },
    )
    monkeypatch.setattr(
        mcp_mod,
        "get_lms_tasks",
        lambda student_id, include_done: seen.append((student_id, include_done)) or [
            {"course_name": "자료구조", "title": "과제 1", "is_done": False, "due_date": None, "task_type": "assignment"},
            {"course_name": "자료구조", "title": "미수강 강의", "is_done": False, "due_date": None, "task_type": "lecture"},
            {"course_name": "영어", "title": "과제 2", "is_done": True, "due_date": None, "task_type": "assignment"},
        ],
    )
    monkeypatch.setattr(mcp_mod, "get_lms_todo_snapshot", lambda _: None)
    monkeypatch.setattr(mcp_mod, "refresh_todo_source", AsyncMock(return_value="needs_reconnect"))
    monkeypatch.setattr(
        mcp_mod,
        "get_lms_courses",
        lambda student_id: [{"student_id": student_id, "course_name": "자료구조"}],
    )
    token = create_portal_access_token("20260009")

    with TestClient(app) as client:
        grades = _tool_call(client, token, "knu_student_data_get", {"section": "cumulative_grades"})
        tasks = _tool_call(client, token, "knu_tasks_list", {"status": "pending", "course_name": "자료"})
        courses = _tool_call(client, token, "knu_student_data_get", {"section": "courses"})
        profile = _tool_call(client, token, "knu_student_data_get", {"section": "profile"})

    assert grades == {"status": "ok", "section": "cumulative_grades", "data": {"gpa": 4.0}}
    assert [(item["title"], item["task_type"]) for item in tasks["tasks"]] == [
        ("과제 1", "assignment"), ("미수강 강의", "lecture"),
    ]
    assert courses == {"status": "ok", "section": "courses",
                       "data": [{"student_id": "20260009", "course_name": "자료구조"}]}
    assert profile["data"]["student_id"] == "20260009"
    assert seen == [("20260009", True)]


def test_counseling_retry_requeues_after_failed_completion(monkeypatch):
    import interfaces.mcp.server as mcp_mod
    from arq.jobs import JobStatus

    class FailedJob:
        def __init__(self, *_args, **_kwargs):
            pass

        async def status(self):
            return JobStatus.complete

        async def result_info(self):
            return type("Result", (), {"success": False})()

    class Pool:
        def __init__(self):
            self.calls = 0

        async def enqueue_job(self, *_args, **_kwargs):
            self.calls += 1
            return None if self.calls == 1 else object()

    pool = Pool()

    async def get_pool():
        return pool

    monkeypatch.setattr(mcp_mod, "Job", FailedJob)
    monkeypatch.setattr(mcp_mod, "get_arq_pool", get_pool)

    job_id = asyncio.run(
        mcp_mod._start_counseling_job("counseling_submit", "20260009", "t", "c", ["학업"])
    )

    assert job_id.startswith("counseling:counseling_submit:")
    assert job_id.endswith(":20260009")
    assert pool.calls == 2


def test_counseling_jobs_do_not_reuse_a_completed_request_with_different_selection(monkeypatch):
    import interfaces.mcp.server as mcp_mod
    from arq.jobs import JobStatus

    class MissingJob:
        def __init__(self, job_id, **_kwargs):
            self.job_id = job_id

        async def status(self):
            return JobStatus.not_found

    class Pool:
        async def enqueue_job(self, *_args, **kwargs):
            return type("Queued", (), {"job_id": kwargs["_job_id"]})()

    async def get_pool():
        return Pool()

    monkeypatch.setattr(mcp_mod, "Job", MissingJob)
    monkeypatch.setattr(mcp_mod, "get_arq_pool", get_pool)

    first = asyncio.run(mcp_mod._start_counseling_job("counseling_prepare", "20260009", None, "online"))
    second = asyncio.run(mcp_mod._start_counseling_job("counseling_prepare", "20260009", "교수 A", "visit"))

    assert first != second


def test_knu_list_notices_returns_server_total(monkeypatch):
    import interfaces.mcp.server as mcp_mod

    seen = []

    def fake_list(*args):
        seen.append(args)
        return {
            "total": 4,
            "offset": 0,
            "returned": 1,
            "as_of": "2026-07-31",
            "time_scope": "current",
            "status": "open",
            "items": [{"id": 9, "title": "장학 공지"}],
        }

    monkeypatch.setattr(mcp_mod, "MCP_AUTH_TOKEN", "unit-mcp-token")
    monkeypatch.setattr(mcp_mod, "list_content_for_scan", fake_list)
    with TestClient(app) as client:
        result = _tool_call(
            client,
            "unit-mcp-token",
            'knu_documents_lookup',
            _notice_lookup_args({
                "categories": ["장학"],
                "status": "open",
            }),
        )

    assert result["total"] == 4
    assert result["items"][0]["title"] == "장학 공지"
    assert seen[0][0:4] == (
        ["장학"],
        "open",
        datetime.date.today(),
        "current",
    )
    assert seen[0][8:10] == ("posted_at", 0)


def test_mcp_department_is_enum_and_school_alias_uses_profile_scope(monkeypatch):
    import interfaces.mcp.server as mcp_mod

    scan_calls = []
    monkeypatch.setattr(mcp_mod, "MCP_AUTH_TOKEN", None)
    monkeypatch.setattr(
        mcp_mod,
        "get_user",
        lambda student_id: {
            "student_id": student_id,
            "major": "컴퓨터공학과",
            "year": 3,
        },
    )
    monkeypatch.setattr(
        mcp_mod,
        "list_content_for_scan",
        lambda *args: scan_calls.append(args) or {"total": 1, "items": []},
    )
    token = create_portal_access_token("20260004")

    with TestClient(app) as client:
        corrected = _tool_call(
            client,
            token,
            'knu_documents_lookup',
            _notice_lookup_args({"departments": ["공주대"]}),
        )
        explicit = _tool_call(
            client,
            token,
            'knu_documents_lookup',
            _notice_lookup_args({"departments": ["경영학과"], "grades": ["2학년"]}),
        )
        invalid = _tool_call_result(
            client,
            token,
            'knu_documents_lookup',
            _notice_lookup_args({"departments": ["존재하지않는학과"]}),
        )

    assert scan_calls[0][4:6] == (["컴퓨터공학과"], [])
    assert corrected["personalization"]["automatic_department"] is True
    assert corrected["personalization"]["profile_grade"] == 3
    assert corrected["filters"]["grade_scope"] == "all"
    assert scan_calls[1][4:6] == (["경영학과"], [2])
    assert explicit["personalization"]["automatic_department"] is False
    assert explicit["filters"]["grade_scope"] == "selected"
    assert invalid["isError"] is True
    assert "departments" in invalid["content"][0]["text"]
    assert len(scan_calls) == 2
