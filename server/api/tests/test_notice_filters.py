from test_agent_runtime_bridge import model_server
"""Multiple notice filters at the authenticated tool and database boundaries."""
import datetime
import asyncio
import json

import pytest
import httpx
from fastapi.testclient import TestClient

from api.deps import create_portal_access_token
from api.main import app
from test_mcp import _notice_lookup_args
from test_mcp import _tool_call, _tool_call_result


COMPOSITE_FILTERS = {
    'departments': ['경영학과', '컴퓨터공학과'],
    'grades': [3, 4],
    'categories': ['장학', '취업(진로)'],
    'status': 'open',
}


def test_multi_filters_override_profile_and_return_full_count(monkeypatch):
    from interfaces.mcp import server
    monkeypatch.setattr(server, 'MCP_AUTH_TOKEN', None)
    monkeypatch.setattr(server, 'get_user', lambda _: {'major': '컴퓨터공학과', 'year': 1})
    seen = []

    def listing(*args):
        seen.append(args)
        return {'total': 47, 'items': [{'id': i} for i in range(args[10])]}

    monkeypatch.setattr(server, 'list_content_for_scan', listing)
    token = create_portal_access_token('20260004')
    with TestClient(app) as client:
        result = _tool_call(client, token, 'knu_documents_lookup', _notice_lookup_args({**COMPOSITE_FILTERS, 'limit': 5}))

    assert seen[0][:6] == (['장학', '취업(진로)'], 'open', datetime.date.today(), 'current',
                           ['경영학과', '컴퓨터공학과'], [3, 4])
    assert result['total'] == 47 and result['returned'] == 5 and result['next_offset'] == 5
    assert result['filters']['grades'] == [3, 4]
    assert result['personalization']['profile_grade'] == 1
    assert not result['personalization']['automatic_department']


@pytest.mark.parametrize('grade_arguments', [{}, {'grades': []}])
def test_default_and_explicit_empty_grades_mean_all(monkeypatch, grade_arguments):
    from interfaces.mcp import server
    monkeypatch.setattr(server, 'MCP_AUTH_TOKEN', None)
    monkeypatch.setattr(server, 'get_user', lambda _: {'major': '컴퓨터공학과', 'year': 3})
    seen = []
    monkeypatch.setattr(server, 'list_content_for_scan', lambda *args: seen.append(args) or {'total': 0, 'items': []})
    with TestClient(app) as client:
        result = _tool_call(client, create_portal_access_token('20260004'), 'knu_documents_lookup', _notice_lookup_args(grade_arguments))
    assert seen[0][0] == [] and seen[0][4:6] == (['컴퓨터공학과'], [])
    assert result['filters']['grade_scope'] == 'all'


def test_repeated_selections_are_deduplicated(monkeypatch):
    from interfaces.mcp import server
    monkeypatch.setattr(server, 'MCP_AUTH_TOKEN', 'unit-mcp-token')
    seen = []
    monkeypatch.setattr(server, 'list_content_for_scan', lambda *args: seen.append(args) or {'total': 0, 'items': []})
    with TestClient(app) as client:
        result = _tool_call(client, 'unit-mcp-token', 'knu_documents_lookup', _notice_lookup_args({
            'departments': ['경영학과', '경영학과', '컴퓨터공학과'],
            'grades': [3, '3학년', 4], 'categories': ['장학', '장학', '취업(진로)'],
        }))
    assert seen[0][0] == ['장학', '취업(진로)']
    assert seen[0][4:6] == (['경영학과', '컴퓨터공학과'], [3, 4])
    assert result['filters']['grades'] == [3, 4]


@pytest.mark.parametrize('arguments', [
    {'grades': [0]}, {'grades': [5]}, {'grades': [True]}, {'grades': [3.5]},
    {'grades': '3학년 이상'}, {'departments': ['미지원학과']},
    {'departments': '경영학과'}, {'categories': ['미지원분류']}, {'categories': '장학'},
])
def test_invalid_filter_values_fail_before_database_lookup(monkeypatch, arguments):
    from interfaces.mcp import server
    monkeypatch.setattr(server, 'MCP_AUTH_TOKEN', 'unit-mcp-token')
    def unexpected(*_): raise AssertionError('invalid filter reached the database')
    monkeypatch.setattr(server, 'list_content_for_scan', unexpected)
    with TestClient(app) as client:
        result = _tool_call_result(client, 'unit-mcp-token', 'knu_documents_lookup', _notice_lookup_args(arguments))
    assert result['isError']


def test_sql_uses_array_parameters_and_keeps_unrestricted_audiences(monkeypatch):
    from db import documents
    from test_db_documents import _Connection, _Pool
    connection = _Connection()
    monkeypatch.setattr(documents, 'sync_pool', _Pool(connection))
    documents.list_content_for_scan(**COMPOSITE_FILTERS, as_of=datetime.date(2026, 10, 14), content_type='notice')
    count_sql, count_params = connection.calls[0]
    assert 'cat.name = ANY(%s)' in count_sql
    assert 'ad.value = ANY(%s)' in count_sql and 'ag.value = ANY(%s)' in count_sql
    assert 'NOT EXISTS' in count_sql and "period ON period.notice_id = n.content_id" in count_sql
    assert "p.kind IN" not in count_sql
    assert 'JOIN notice_target' not in count_sql
    assert count_params == [['장학', '취업(진로)'], datetime.date(2026, 10, 14), datetime.date(2026, 10, 14),
                            ['경영학과', '컴퓨터공학과'], ['경영학과', '컴퓨터공학과'],
                            ['3학년', '3', '4학년', '4'], 'notice']
    assert connection.calls[1][1] == [*count_params, 0, 30]


@pytest.mark.parametrize('transport', ['responses', 'chat_completions'])
@pytest.mark.parametrize('include_items', [True, False])
def test_client_agent_calls_real_multi_filter_tool_and_receives_sql_total(monkeypatch, transport, include_items, model_server):
    """The provider is scripted; the shared client tool catalog and execution are real."""
    from interfaces.http.client import chat
    from interfaces.mcp import server
    question = '지금 신청할 수 있는 경영학과,컴퓨터공학과 3학년 이상 장학금,취업 공지 몇개있어'
    calls, requests = [], []
    monkeypatch.setattr(server, 'get_user', lambda _: {'major': '컴퓨터공학과', 'year': 1})

    def listing(*args, **kwargs):
        calls.append(args)
        assert kwargs.get('count_only', False) == (not include_items)
        return {'total': 47, 'items': [] if not include_items else [{'id': i} for i in range(5)]}

    monkeypatch.setattr(server, 'list_content_for_scan', listing)
    from test_document_contracts import _provider,_answer
    steps=[('knu_documents_lookup', _notice_lookup_args({
        'include_items':include_items, **COMPOSITE_FILTERS, 'limit':5})),(None,{})]
    _provider(monkeypatch,chat,transport,steps,requests,model_server)
    answer=asyncio.run(_answer(chat,transport,question,student_id='20260004'))
    assert answer == '조건에 맞는 공지는 47개입니다.' and len(requests) == 2
    assert len(calls) == 1 and calls[0][0] == ['장학', '취업(진로)'] and calls[0][4:6] == (['경영학과', '컴퓨터공학과'], [3, 4])
    tools = requests[0]['tools']
    definitions = [tool.get('function', tool) for tool in tools]
    schema = next(tool['parameters'] for tool in definitions if tool['name'] == 'knu_documents_lookup')
    assert {'limit', 'scope'} <= schema['properties'].keys()
    assert {'departments', 'grades', 'categories'} <= schema['properties']['scope']['properties'].keys()
    model_input = requests[-1]['input' if transport == 'responses' else 'messages']
    outputs = [item.get('output', '') or item.get('content', '') for item in model_input
               if item.get('type') == 'function_call_output' or item.get('role') == 'tool']
    result = json.loads(outputs[-1])
    assert result['total'] == 47 and result['returned'] == (5 if include_items else 0)
    assert result['filters']['grades'] == [3, 4] and result['operation'] == 'list' and result['include_items'] == include_items


def test_student_level_and_enrollment_filters_reach_sql_list(monkeypatch):
    from interfaces.mcp import server
    monkeypatch.setattr(server,'MCP_AUTH_TOKEN','unit-mcp-token')
    seen=[]
    monkeypatch.setattr(server,'list_content_for_scan',lambda *args,**kwargs:seen.append(kwargs) or {'total':0,'items':[]})
    with TestClient(app) as client:
        result=_tool_call(client,'unit-mcp-token','knu_documents_lookup',_notice_lookup_args({'content_type':'notice','student_levels':['undergraduate'],'enrollment_statuses':['on_leave']}))
    assert seen[0]['student_levels']==['undergraduate'] and seen[0]['enrollment_statuses']==['on_leave']
    assert result['filters']['student_levels']==['undergraduate']
