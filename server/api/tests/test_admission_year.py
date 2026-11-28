from test_agent_runtime_bridge import model_server
"""Admission cohort comes from the authenticated student ID, independently of grade."""
import asyncio
import json

import httpx
import pytest
from fastapi.testclient import TestClient

from api.deps import create_portal_access_token
from api.main import app
from db.users import admission_year_from_student_id
from test_mcp import _tool_call


@pytest.mark.parametrize('student_id, expected', [
    ('202200123', 2022), ('20231234', 2023), ('199904321', 1999),
    (' 202200123 ', 2022), (None, None), ('', None), ('2022', None),
    ('testuser', None), ('2022abc', None), ('２０２２０３２３６', None), ('000012345', None),
])
def test_student_id_admission_year(student_id, expected):
    assert admission_year_from_student_id(student_id) == expected


def test_get_user_exposes_computed_admission_year_without_extra_db_query(monkeypatch):
    from db import users
    from test_db_documents import _Pool
    calls = []
    class Result:
        def fetchone(self):
            return ('202200123', '시험 학생', '컴퓨터공학과', 1, '', None, None, None, None,
                    None, None, None, None, None, None)
    class Connection:
        def execute(self, query, params):
            calls.append((str(query), params))
            return Result()
    monkeypatch.setattr(users, 'sync_pool', _Pool(Connection()))
    profile = users.get_user('202200123')
    assert profile['year'] == 1 and profile['admission_year'] == 2022
    assert len(calls) == 1 and calls[0][1] == ('202200123',)


@pytest.mark.parametrize('current_grade', [1, 4])
def test_authenticated_profile_and_search_keep_admission_year_separate(monkeypatch, current_grade):
    from interfaces.mcp import server
    monkeypatch.setattr(server, 'MCP_AUTH_TOKEN', None)
    calls = []
    monkeypatch.setattr(server, 'get_user', lambda student: {
        'student_id': student, 'major': '컴퓨터공학과', 'year': current_grade})
    monkeypatch.setattr(server, 'search_documents', lambda query, keywords, **kw:
        calls.append((query, keywords, kw)) or {'status': 'no_results', 'candidates': []})
    token = create_portal_access_token('202200123')
    with TestClient(app) as client:
        profile = _tool_call(client, token, 'knu_student_data_get', {'section': 'profile'})
        own = _tool_call(client, token, 'knu_documents_search', {
            'query': '컴퓨터공학과 2022년 입학생 교과과정', 'keywords': ['교과과정'], 'scope': {'type':'academic'}})
        explicit = _tool_call(client, token, 'knu_documents_search', {
            'query': '경영학과 2024년 입학생 2학년 교과과정', 'keywords': ['교과과정'],
            'scope': {'type':'academic', 'departments': ['경영학과']}})
    assert profile['data']['admission_year'] == 2022 and profile['data']['year'] == current_grade
    assert calls[0][2]['departments'] == ['컴퓨터공학과']
    assert own['personalization']['profile_admission_year'] == 2022
    assert calls[1][0] == '경영학과 2024년 입학생 2학년 교과과정'
    assert calls[1][2]['departments'] == ['경영학과']
    assert explicit['personalization']['profile_admission_year'] == 2022
    assert all(call[2]['year'] is None for call in calls)


@pytest.mark.parametrize('transport', ['responses', 'chat_completions'])
def test_my_curriculum_agent_reads_sql_page_without_embedding(monkeypatch, transport, model_server):
    from interfaces.http.client import chat
    from interfaces.mcp import server
    question = '내 교과과정 궁금해'
    requests, reads = [], []
    monkeypatch.setattr(server, 'get_user', lambda student: {
        'student_id': student, 'major': '컴퓨터공학과', 'year': 1})
    table = '<table><tr><td>' + '전체 학년 교과과정 원문 ' * 600 + '</td></tr></table>'
    def read(department, year, **kw):
        reads.append((department, year, kw))
        if kw['max_chars'] < len(table):
            return {'status': 'page_exceeds_budget', 'pages': [],
                    'omitted_page': {'offset': 0, 'required_chars': len(table)}}
        return {'status': 'ok', 'pages': [{'content_id':15,'page_number': 5, 'content': table}]}
    monkeypatch.setattr(server, 'get_curriculum_pages', read)
    def unexpected(*_, **__): raise AssertionError('curriculum must not use embedding search')
    monkeypatch.setattr(server, 'search_documents', unexpected)
    from test_document_contracts import _provider,_answer
    steps=[('knu_documents_lookup',{'scope':{'type':'curriculum'},'max_chars':1000}),('knu_documents_lookup',{'scope':{'type':'curriculum'},'max_chars':24000}),(None,{})]
    _provider(monkeypatch,chat,transport,steps,requests,model_server,final_text='2022년 입학생 기준 교과과정 5페이지입니다.')
    answer=asyncio.run(_answer(chat,transport,question))
    assert len(requests) == 3 and len(reads) == 2
    assert all(r[:2] == ('컴퓨터공학과', 2022) for r in reads)
    assert '2022년 입학생' in answer
    final_inputs = requests[-1]['input' if transport == 'responses' else 'messages']
    result = json.loads(next(item.get('output') or item.get('content') for item in reversed(final_inputs)
        if item.get('type') == 'function_call_output' or item.get('role') == 'tool'))
    assert result.get('pages'),result
    assert result['pages'][0]['content'] == table
