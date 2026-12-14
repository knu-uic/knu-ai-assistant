"""Public document tools for SQL counts/lists, curriculum pages and hybrid retrieval."""
import pytest
from fastapi.testclient import TestClient

from api.main import app
from test_mcp import _curriculum_lookup_args, _notice_lookup_args
from test_mcp import _tool_call, _tool_call_result


@pytest.mark.parametrize('total', [0, 47])
def test_count_uses_exact_sql_total_without_listing_or_embedding(monkeypatch, total):
    from db import documents
    from interfaces.mcp import server
    from test_db_documents import _Pool
    calls = []

    class Result:
        def fetchone(self): return (total,)

    class Connection:
        def execute(self, sql, params):
            calls.append((sql, params))
            assert 'SELECT count(*)' in sql
            return Result()

    monkeypatch.setattr(server, 'MCP_AUTH_TOKEN', 'unit-mcp-token')
    monkeypatch.setattr(documents, 'sync_pool', _Pool(Connection()))
    def unexpected(*_, **__): raise AssertionError('SQL count invoked semantic retrieval')
    monkeypatch.setattr(server, 'search_documents', unexpected)
    with TestClient(app) as client:
        result = _tool_call(client, 'unit-mcp-token', 'knu_documents_lookup', _notice_lookup_args({
            'include_items':False, 'content_type':'notice', 'departments':['컴퓨터공학과','경영학과'],
            'categories':['장학','취업(진로)'], 'grades':[3,4], 'status':'open',
            'time_scope':'current', 'keywords':['51038']}))
    assert len(calls) == 1 and 'EXISTS' in calls[0][0]
    assert result['total'] == total and result['items'] == [] and result['returned'] == 0
    assert result['next_offset'] is None and result['retrieval_method'] == 'sql'
    assert result['operation'] == 'list' and result['include_items'] is False
    assert result['filters']['grades'] == [3, 4] and 'as_of' in result


@pytest.mark.parametrize(('mode', 'arguments'), [
    ('search', {}), ('search', {'query': '   '}),
    ('list', {'operation': 'count', 'content_type': 'notice'}),
    ('list', {'include_items': False, 'content_type': 'academic'}),
    ('list', {'include_items': False, 'offset': 1}),
    ('list', {'include_items': False, 'limit': 5}),
    ('list', {'query': '장학 신청 방법'}),
    ('search', {'query': '장학', 'admission_year': 2022}),
    ('search', {'query': '장학', 'grades': [3]}), ('search', {'query': '장학', 'status': 'open'}),
    ('search', {'query': '장학', 'limit': 11}), ('search', {'query': '장학', 'max_chars': 24001}),
    ('curriculum', {'departments': ['경영학과', '컴퓨터공학과']}),
    ('curriculum', {'year': 2022}),
    ('curriculum', {'query': '교과과정'}),
    ('curriculum', {'limit': 5}),
    ('search', {'query': '장학', 'department': '경영학과'}), ('search', {'query': '장학', 'category': '장학'}),
    ('search', {'query': '장학', 'include_items': False}),
    ('curriculum', {'include_items': False}),
    ('list', {'include_items': 'false'}), ('list', {'include_items': 0}), ('list', {'include_items': None}),
])
def test_conflicting_modes_and_old_scalar_filters_fail_before_read(monkeypatch, mode, arguments):
    from interfaces.mcp import server
    monkeypatch.setattr(server, 'MCP_AUTH_TOKEN', 'unit-mcp-token')
    calls = []
    def unexpected(*_, **__):
        calls.append(True)
        raise AssertionError('Invalid combination reached data access')
    for name in ('list_content_for_scan','get_curriculum_pages','search_documents'):
        monkeypatch.setattr(server, name, unexpected)
    with TestClient(app) as client:
        name = 'knu_documents_search' if mode == 'search' else 'knu_documents_lookup'
        if mode == 'curriculum' and 'query' not in arguments:
            arguments = _curriculum_lookup_args(arguments)
        result = _tool_call_result(client, 'unit-mcp-token', name, arguments)
    assert result['isError']
    assert calls == []


def test_curriculum_uses_original_budget_and_profile_incomplete_is_not_evidence(monkeypatch):
    from interfaces.mcp import server
    monkeypatch.setattr(server, 'MCP_AUTH_TOKEN', 'unit-mcp-token')
    with TestClient(app) as client:
        result = _tool_call(client, 'unit-mcp-token', 'knu_documents_lookup', _curriculum_lookup_args({}))
    assert result['status'] == 'profile_incomplete'


@pytest.mark.parametrize('mode', ['search','list','curriculum'])
def test_mode_specific_defaults_reach_data_access(monkeypatch, mode):
    from interfaces.mcp import server
    seen = []
    monkeypatch.setattr(server, 'MCP_AUTH_TOKEN', 'unit-mcp-token')
    if mode == 'search':
        def read(*args, **kwargs):
            seen.append(kwargs)
            return {'status':'no_results','candidates':[]}
        monkeypatch.setattr(server, 'search_documents', read)
        arguments = {'query':'신청 방법'}
    elif mode == 'list':
        def read(*args):
            seen.append({'limit':args[10]})
            return {'total':0,'items':[]}
        monkeypatch.setattr(server, 'list_content_for_scan', read)
        arguments = {}
    else:
        def read(*args, **kwargs):
            seen.append(kwargs)
            return {'status':'not_found','pages':[]}
        monkeypatch.setattr(server, 'get_curriculum_pages', read)
        arguments = {'departments':['컴퓨터공학과'],'admission_year':2022}
    with TestClient(app) as client:
        name = 'knu_documents_search' if mode == 'search' else 'knu_documents_lookup'
        if mode == 'curriculum':
            arguments = _curriculum_lookup_args(arguments)
        result = _tool_call(client, 'unit-mcp-token', name, arguments)
    assert seen[0]['limit'] == {'search':5,'list':30,'curriculum':2}[mode]
    if mode == 'list':
        assert result['include_items'] is True
    if mode != 'list':
        assert seen[0]['max_chars'] == (6000 if mode == 'search' else 24000)


def test_public_schema_counts_without_a_selector():
    import asyncio
    from interfaces.http.client.chat import _tool_catalog
    definitions, _ = asyncio.run(_tool_catalog())
    schema = next(item['parameters'] for item in definitions if item['name'] == 'knu_documents_lookup')
    properties = schema['properties']
    assert any(branch.get('minimum') == 0 for branch in properties['limit']['anyOf'])
    assert not {'count', 'query', 'operation'} & properties.keys()


@pytest.mark.parametrize('keywords', [[], ['없는단어']])
def test_hybrid_fallback_keeps_all_sql_filters(monkeypatch, keywords):
    from interfaces.mcp import server
    from retrieval import hybrid
    from test_hybrid_search import vector
    calls = []
    monkeypatch.setattr(server, 'MCP_AUTH_TOKEN', 'unit-mcp-token')
    monkeypatch.setattr(hybrid, 'embed_query', lambda *_: [1., 0.])
    monkeypatch.setattr(hybrid, 'search_keyword_documents', lambda *_, **__: ([], 0))
    monkeypatch.setattr(hybrid, 'search_chunks', lambda *_, **kw: calls.append(kw) or [vector(1)])
    monkeypatch.setattr(hybrid, 'rerank_scores', lambda *_: [1.])
    filters = {'departments':['경영학과','컴퓨터공학과'], 'grades':[3,4],
               'categories':['장학','취업(진로)'], 'status':'open'}
    with TestClient(app) as client:
        result = _tool_call(client, 'unit-mcp-token', 'knu_documents_search', {
            'query':'장학 신청 방법', 'keywords':keywords, 'scope':{'type':'notice', **filters}})
    assert all(calls[0][key] == value for key, value in filters.items())
    assert result['filters']['grades'] == [3,4] and result['retrieval_method'] == 'hybrid'
    assert result['semantic_fallback'] == bool(keywords)


def test_changing_notice_filters_invalidates_turn_ranking(monkeypatch):
    from api.chat_context import CURRENT_TURN, TurnContext
    from retrieval import hybrid
    calls = []
    monkeypatch.setattr(hybrid, 'embed_query', lambda *_: calls.append(True) or [1.,0.])
    monkeypatch.setattr(hybrid, 'search_chunks', lambda *_, **__: [])
    token = CURRENT_TURN.set(TurnContext())
    try:
        hybrid.search_documents('장학', grades=[3])
        hybrid.search_documents('장학', grades=[3], offset=5)
        hybrid.search_documents('장학', grades=[4])
        hybrid.search_documents('장학', grades=[4], status='open')
    finally:
        CURRENT_TURN.reset(token)
    assert len(calls) == 3


@pytest.mark.parametrize(('status', 'operator'), [('open', 'IN'), ('in_progress', 'NOT IN')])
def test_keyword_filters_bind_arrays_and_schedule_dates(status, operator):
    from db.keyword_search import _content_filters
    from notice_deadlines import notice_today
    params = {}
    sql = ' '.join(_content_filters(params, content_type='notice',
        departments=['경영학과','컴퓨터공학과'], categories=['장학','취업(진로)'],
        grades=[3,4], status=status, time_scope='current', year=2026))
    assert params['departments'] == ['경영학과','컴퓨터공학과']
    assert params['grades'] == ['3학년','3','4학년','4']
    assert params['application_date0'] == params['application_date1'] == notice_today()
    assert '%s' not in sql
    assert f"period.kind {operator} ('application', 'document_submission', 'registration')" in sql
    assert "period.ends_on>=%(application_date1)s" in sql
