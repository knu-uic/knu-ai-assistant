"""List pagination at the authenticated MCP boundary."""
import datetime
from unittest.mock import AsyncMock

import pytest
from fastapi.testclient import TestClient

from api.deps import create_portal_access_token
from api.main import app
from test_mcp import _notice_lookup_args
from test_mcp import _tool_call, _tool_call_result


def test_notices_can_read_past_thirty_and_keep_filters(monkeypatch):
    from interfaces.mcp import server
    monkeypatch.setattr(server, 'MCP_AUTH_TOKEN', 'unit-mcp-token')
    rows = [{'id': i, 'title': f'장학금 {i}'} for i in range(45)]
    calls = []
    def listing(*args):
        calls.append(args)
        offset, limit = args[9:11]
        selected = rows[offset:offset + limit]
        return {'total': len(rows), 'returned': len(selected), 'offset': offset, 'items': selected}
    monkeypatch.setattr(server, 'list_content_for_scan', listing)
    filters = {'categories': ['장학'], 'status': 'open', 'time_scope': 'all'}
    with TestClient(app) as client:
        first = _tool_call(client, 'unit-mcp-token', 'knu_documents_lookup', _notice_lookup_args(filters))
        second = _tool_call(client, 'unit-mcp-token', 'knu_documents_lookup', _notice_lookup_args({**filters, 'offset': first['next_offset']}))
        beyond = _tool_call(client, 'unit-mcp-token', 'knu_documents_lookup', _notice_lookup_args({**filters, 'offset': 45}))
    assert first['returned'] == 30 and first['next_offset'] == 30 and first['total'] == 45
    assert second['returned'] == 15 and second['next_offset'] is None
    assert first['items'] + second['items'] == rows
    assert beyond['returned'] == 0 and beyond['next_offset'] is None and beyond['total'] == 45
    assert all(args[0:2] == (['장학'], 'open') and args[3] == 'all' for args in calls)
    assert [args[9:11] for args in calls] == [(0, 30), (30, 30), (45, 30)]


def test_lms_paginates_after_student_status_and_course_filtering(monkeypatch):
    from interfaces.mcp import server
    monkeypatch.setattr(server, 'MCP_AUTH_TOKEN', None)
    seen = []
    rows = [{'id': i, 'title': f'과제 {i}', 'course_name': '자료구조', 'is_done': False,
             'task_type': 'assignment', 'due_date': datetime.date(2026, 10, 20)} for i in range(140)]
    rows[139].update(task_type='lecture', title='남은 강의')
    rows += [{'id': 140 + i, 'course_name': '영어', 'is_done': False} for i in range(40)]
    rows += [{'id': 180 + i, 'course_name': '자료구조', 'is_done': True} for i in range(5)]
    def tasks(student, include_done):
        seen.append((student, include_done))
        return rows
    monkeypatch.setattr(server, 'get_lms_tasks', tasks)
    monkeypatch.setattr(server, 'get_lms_todo_snapshot', lambda _: None)
    monkeypatch.setattr(server, 'refresh_todo_source', AsyncMock(return_value='needs_reconnect'))
    filters = {'status': 'pending', 'course_name': '자료'}
    token = create_portal_access_token('20260009')
    with TestClient(app) as client:
        first = _tool_call(client, token, 'knu_tasks_list', filters)
        second = _tool_call(client, token, 'knu_tasks_list', {**filters, 'offset': first['next_offset']})
        empty = _tool_call(client, token, 'knu_tasks_list', {**filters, 'offset': 150})
        done = _tool_call(client, token, 'knu_tasks_list', {'status': 'done', 'course_name': '자료', 'limit': 2})
        lecture = _tool_call(client, token, 'knu_tasks_list', {**filters, 'task_type': 'lecture', 'limit': 1})
    assert first['total'] == second['total'] == 140
    assert first['returned'] == first['next_offset'] == 100
    assert second['returned'] == 40 and second['next_offset'] is None
    assert [r['id'] for r in first['tasks'] + second['tasks']] == list(range(140))
    assert first['tasks'][0]['due_date'] == '2026-10-20'
    assert empty['tasks'] == [] and empty['next_offset'] is None
    assert done['total'] == 5 and done['returned'] == done['next_offset'] == 2
    assert lecture['total'] == 1 and lecture['next_offset'] is None
    assert [row['id'] for row in lecture['tasks']] == [139]
    assert seen == [('20260009', True)] * 5


@pytest.mark.parametrize('name, arguments', [
    ('knu_documents_lookup', { 'offset': -1}), ('knu_documents_lookup', { 'limit': 51}),
    ('knu_documents_lookup', { 'limit': 0, 'offset': 1}), ('knu_tasks_list', {'offset': -1}),
    ('knu_tasks_list', {'limit': 101}), ('knu_tasks_list', {'limit': 0}),
])
def test_list_range_validation_rejects_bad_parameters_before_storage(monkeypatch, name, arguments):
    from interfaces.mcp import server
    monkeypatch.setattr(server, 'MCP_AUTH_TOKEN', 'unit-mcp-token')
    def unexpected(*_args): raise AssertionError('Invalid range reached storage')
    monkeypatch.setattr(server, 'list_content_for_scan', unexpected)
    monkeypatch.setattr(server, 'get_lms_tasks', unexpected)
    monkeypatch.setattr(server, 'get_lms_todo_snapshot', unexpected)
    with TestClient(app) as client:
        result = _tool_call_result(client, 'unit-mcp-token', name, arguments)
    assert result['isError'] is True


def test_unlinked_lms_returns_explicit_empty_pagination(monkeypatch):
    from interfaces.mcp import server
    monkeypatch.setattr(server, 'MCP_AUTH_TOKEN', 'unit-mcp-token')
    monkeypatch.setattr(server, '_student_id_for_principal', lambda _: None)
    with TestClient(app) as client:
        result = _tool_call(client, 'unit-mcp-token', 'knu_tasks_list', {'offset': 100})
    assert result == {'status': 'not_linked', 'tasks': [], 'total': 0, 'offset': 100,
                      'limit': 100, 'returned': 0, 'next_offset': None}
