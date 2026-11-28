"""Shared MCP document tools and both PICK model API loops."""
import asyncio
from copy import deepcopy
import json
import time

import jsonschema
import pytest
from fastapi.testclient import TestClient

from api.main import app
from test_agent_runtime_bridge import model_server
from api.document_contracts import DOCUMENT_TOOL_ARGUMENTS, TextLookupArguments, search_tool_result
from test_mcp import _notice_lookup_args
from test_mcp import _mcp_request, _tool_call, _tool_call_result


def test_search_is_or_only_but_list_retains_explicit_match_mode():
    from api.document_contracts import TextLookupArguments, ChunkSearchArguments, ListArguments
    for schema in (TextLookupArguments, ChunkSearchArguments):
        assert 'match_mode' not in schema.model_json_schema()['properties']
    with pytest.raises(ValueError):
        TextLookupArguments(query='캠퍼스 본교', match_mode='all')
    assert ListArguments(keywords=['캠퍼스','본교']).match_mode == 'all'
    assert ListArguments(keywords=['캠퍼스','본교'], match_mode='any').match_mode == 'any'


def test_model_search_compacts_attachment_metadata_without_changing_evidence():
    file_ref = 'knu:file:8'
    document_ref = 'knu:document:7'
    download_url = '/api/attachments/8/download'
    hits = [
        {'matched_chunk': f'근거 {page}', 'rerank_score': score, 'file_ref': file_ref,
         'attachment_name': '안내.pdf',
         'source': {'filename': '안내.pdf', 'download_url': download_url, 'page_start': page,
                    'source_url': f'/api/attachments/8/pages/{page}'},
         'detail_arguments': {'document_ref': document_ref, 'file_ref': file_ref, 'page_start': page}}
        for page, score in enumerate((0.99, 0.97, 0.96, 0.08), start=1)
    ]
    hits[-1]['source'].update(table_id='table-1', block_id='block-1', row_start=2, table_row_count=8)
    other_file = {'file_ref': 'knu:file:9', 'attachment_name': '안내.pdf', 'matched_chunk': '별도 파일',
                  'detail_arguments': {'document_ref': document_ref, 'file_ref': 'knu:file:9'}}
    result = {'status': 'ok', 'candidate_pool_limit': 50, 'warnings': ['candidate_pool_capped'],
              'next_action': 'documents_read',
              'next_offset': 15, 'filters': {'time_scope': 'current'}, 'candidates': [
                  {'title': '안내', 'document_ref': document_ref, 'rerank_score': 0.99,
                   'file_ref': file_ref, 'attachment_name': '안내.pdf',
                   'detail_arguments': hits[0]['detail_arguments'],
                   'matched_chunks': [*hits, other_file]},
              ]}
    raw = deepcopy(result)
    visible = search_tool_result(TextLookupArguments(query='안내'), result)

    candidate, = visible['candidates']
    previews = candidate['matched_chunks']
    assert [hit['matched_chunk'] for hit in previews] == [hit['matched_chunk'] for hit in raw['candidates'][0]['matched_chunks']]
    assert 'candidate_pool_limit' not in visible and 'rerank_score' not in candidate
    assert visible['attachments_by_file_ref'] == {file_ref: {'filename': '안내.pdf', 'download_url': download_url}}
    assert {'attachment_name', 'file_ref', 'detail_arguments'}.isdisjoint(candidate)
    for hit, original in zip(previews[:-1], hits):
        assert 'rerank_score' not in hit and 'attachment_name' not in hit
        page = original['source']['page_start']
        assert hit['source_ref'] == f'knu:read:7/8/p{page}-{page}'
        assert 'detail_arguments' not in hit
        assert hit['source'] == {key: val for key, val in original['source'].items()
                                 if key not in {'filename', 'download_url'}}
    assert previews[-2]['table_ref'] == 'knu:read:7/8/p4-4/bblock-1/r2-2'
    assert previews[-1] == other_file
    assert visible['next_offset'] == 15 and visible['warnings'] == raw['warnings']
    assert 'next_action' not in visible
    assert visible['historical_search_arguments'] == {'query': '안내', 'time_scope': 'historical'}
    assert result == raw


def test_mcp_and_app_share_ranked_excerpts_and_read_arguments(monkeypatch):
    from api.deps import create_portal_access_token
    from interfaces.http.client import chat
    from interfaces.mcp import server
    from test_document_scope import sample

    arguments = {'query': '지원 안내', 'keywords': ['지원']}
    ref = {'document_ref': 'knu:document:100', 'file_ref': 'knu:file:200', 'page_start': 2}
    fallback = {'document_ref': 'knu:document:100', 'file_ref': 'knu:file:201'}
    candidate = {'content_id': 100, 'title': '지원 안내', 'rerank_score': .5,
                 'detail_arguments': fallback,
                 'matched_chunks': [{'matched_chunk': '일정은 다음과 같습니다.', 'attachment_id': 200,
                                     'detail_arguments': ref, 'rerank_score': .5},
                                    {'matched_chunk': '페이지 정보가 없는 자료', 'attachment_id': 201,
                                     'detail_arguments': fallback, 'rerank_score': .4}]}

    async def lookup(args, scope):
        return {'status': 'ok', 'candidates': [deepcopy(candidate)], 'next_offset': 3,
                'next_action': 'documents_read'}

    monkeypatch.setattr(server, '_search_documents', lookup)
    monkeypatch.setattr(server, 'get_user', lambda _: {})
    monkeypatch.setattr('adapters.knu_documents.get_stored_document', lambda *_: sample())
    monkeypatch.setattr('adapters.knu_documents.attachment_document_id', lambda key: 100 if key == 200 else None)
    monkeypatch.setenv('KNU_PUBLIC_BASE_URL', 'https://api.example.test')
    token = create_portal_access_token('20260001')
    with TestClient(app) as client:
        def read_data(arguments):
            response = client.post('/api/document-data/read', json=arguments,
                                   headers={'Authorization': f'Bearer {token}'})
            assert response.status_code == 200, response.text
            return response.json()

        external = _tool_call(client, token, 'knu_documents_search', arguments)
        found, other = external['candidates'][0]['matched_chunks']
        selected = {'source_ref': found['source_ref']}
        external_read = read_data(selected)
        fallback_read = read_data(other['detail_arguments'])
        external_file_read = read_data({'file_ref': ref['file_ref'], 'page_start': 2})

    async def app_search():
        definitions, allowed = await chat._tool_catalog()
        tools = {tool['name']: tool for tool in definitions}
        result = await chat._run_tool_call(allowed, 'knu_documents_search', arguments, '20260001')
        original = await chat._run_tool_call(allowed, 'documents_read', selected, '20260001')
        return result.structured_content, original.structured_content, tools['documents_read']['parameters']

    app_search_value, app_read_value, read_schema = asyncio.run(app_search())
    assert app_search_value == external
    assert app_read_value == external_read
    assert external_file_read['selected_scope'] == external_read['selected_scope']
    assert external_file_read['content'] == external_read['content']
    assert 'PPT 2슬라이드' in external_read['content'] and 'PPT 1슬라이드' not in external_read['content']
    assert '다른 PDF 본문' in fallback_read['content']
    assert 'detail_arguments' not in found
    assert 'source_ref' not in other and other['detail_arguments'] == fallback
    assert [hit['matched_chunk'] for hit in external['candidates'][0]['matched_chunks']] == [
        hit['matched_chunk'] for hit in candidate['matched_chunks']]
    assert 'next_action' not in external and 'detail_arguments' not in external['candidates'][0]
    assert external['next_offset'] == 3
    assert external['historical_search_arguments'] == {**arguments, 'scope': {'type': 'all', 'time_scope': 'historical'}}
    validator = jsonschema.Draft202012Validator(read_schema)
    assert validator.is_valid(selected) and validator.is_valid(ref)
    assert validator.is_valid({'file_ref': ref['file_ref'], 'page_start': 2})
    assert validator.is_valid({'file_ref': ref['file_ref'], 'scope': 'attachment'})
    assert not validator.is_valid({'file_ref': ref['file_ref']})


def test_empty_arguments_executes_default_list(monkeypatch):
    from interfaces.mcp import server
    seen=[]
    monkeypatch.setattr(server,'MCP_AUTH_TOKEN','unit-mcp-token')
    monkeypatch.setattr(server,'list_content_for_scan',lambda *args:seen.append(args) or {'total':0,'items':[]})
    with TestClient(app) as client:
        result=_tool_call(client,'unit-mcp-token','knu_documents_lookup',_notice_lookup_args({}))
    assert result['status']=='no_results' and result['include_items'] is True
    assert seen[0][10]==30 and seen[0][11]=='notice'


def test_open_notices_keep_an_exact_zero_instead_of_counting_archived_notices(monkeypatch):
    from interfaces.mcp import server

    scopes = []
    monkeypatch.setattr(server, 'MCP_AUTH_TOKEN', 'unit-mcp-token')
    def lookup(*args, **options):
        scopes.append(args[3])
        return {'total':0,'items':[]}
    monkeypatch.setattr(server, 'list_content_for_scan', lookup)
    with TestClient(app) as client:
        result = _tool_call(client, 'unit-mcp-token', 'knu_documents_lookup',
                            {'limit':0,'scope':{'categories':['장학'],'status':'open'}})
    assert result['total'] == 0 and scopes == ['current']


@pytest.mark.parametrize('operation', ['list', 'search'])
@pytest.mark.parametrize('arguments, current_has_results, expected_scopes', [
    ({}, True, ['current']),
    ({}, False, ['current', 'historical']),
    ({'time_scope': 'historical'}, False, ['historical']),
    ({'time_scope': 'current'}, False, ['current']),
    ({'time_scope': 'all'}, False, ['all']),
    ({'offset': 30}, False, ['current']),
])
def test_notice_tools_expand_only_when_current_scope_is_implicit_and_empty(
    monkeypatch, operation, arguments, current_has_results, expected_scopes,
):
    from interfaces.mcp import server

    seen = []

    async def lookup(args, scope):
        seen.append((args.time_scope, scope['departments']))
        found = args.time_scope == 'historical' or current_has_results
        return {'status': 'ok' if found else 'no_results'}

    monkeypatch.setattr(server, 'MCP_AUTH_TOKEN', 'unit-mcp-token')
    monkeypatch.setattr(server, '_list_documents', lookup)
    monkeypatch.setattr(server, '_search_documents', lookup)
    payload = _notice_lookup_args({'departments': ['소프트웨어학과', '소프트웨어공학과'], **arguments})
    if operation == 'search':
        payload['query'] = '교육 신청 자격'
    name = 'knu_documents_lookup' if operation == 'list' else 'knu_documents_search'
    with TestClient(app) as client:
        result = _tool_call(client, 'unit-mcp-token', name, payload)

    assert seen == [(scope, ['소프트웨어공학과']) for scope in expected_scopes]
    assert result['filters']['time_scope'] == expected_scopes[-1]
    assert result.get('searched_time_scopes') == (expected_scopes if len(expected_scopes) > 1 else None)


@pytest.mark.parametrize(('name', 'payload'), [
    ('knu_documents', {'operation': 'search', 'query': '등록금'}),
    ('knu_documents_lookup', {'arguments': {}}),
    ('knu_documents_lookup', {'query': '등록금'}),
    ('knu_documents_search', {'include_items': False}),
    ('knu_documents_search', {'query': '등록금', 'admission_year': 2022}),
    ('knu_documents_lookup', {'scope': {'type':'curriculum'}, 'query': '등록금'}),
    ('knu_documents_lookup', {'scope': {'type':'notice', 'admission_year':2022}}),
    ('knu_documents_search', {'query':'전공필수', 'scope': {'type':'curriculum', 'categories':['장학']}}),
])
def test_document_tools_reject_mixed_arguments_before_data_access(monkeypatch, name, payload):
    from interfaces.mcp import server

    calls = []
    monkeypatch.setattr(server, 'MCP_AUTH_TOKEN', 'unit-mcp-token')
    def unexpected(*_, **__):
        calls.append(True)
        raise AssertionError('invalid input reached data')

    for lookup in ('list_content_for_scan', 'search_documents', 'get_curriculum_pages'):
        monkeypatch.setattr(server, lookup, unexpected)
    with TestClient(app) as client:
        result = _tool_call_result(client, 'unit-mcp-token', name, payload)
    assert result['isError'] and not calls


def _definition(request, name):
    return next(t.get('function', t) for t in request['tools'] if t.get('function', t)['name'] == name)


def test_chat_uses_the_mcp_document_tool_definitions(monkeypatch):
    from interfaces.http.client.chat import _tool_catalog
    from interfaces.mcp import server

    def unexpected(*_, **__):
        raise AssertionError('tools/list accessed the database')
    monkeypatch.setattr(server, 'MCP_AUTH_TOKEN', 'unit-mcp-token')
    for lookup in ('_profile_for_principal', 'list_content_for_scan', 'search_documents', 'get_curriculum_pages'):
        monkeypatch.setattr(server, lookup, unexpected)
    with TestClient(app) as client:
        response = _mcp_request(
            client, {'jsonrpc': '2.0', 'id': 1, 'method': 'tools/list'}, 'unit-mcp-token')
        mcp_tools = {tool['name']: tool for tool in response.json()['result']['tools']}
    definitions, _ = asyncio.run(_tool_catalog())
    chat_tools = {tool['name']: tool for tool in definitions}
    assert len(mcp_tools) == 7 and len(chat_tools) == 13
    for name in ('knu_student_data_get', 'knu_tasks_list'):
        assert chat_tools[name]['description'] == mcp_tools[name]['description']
        assert chat_tools[name]['parameters'] == mcp_tools[name]['inputSchema']
    jsonschema.validate({'section': 'courses'}, chat_tools['knu_student_data_get']['parameters'])
    for name, payload in (
        ('knu_documents_lookup', {'limit': 0}),
        ('knu_documents_search', {'query': '등록금'}),
        ('knu_documents_search', {'scope': {'type':'document','document_ref':'knu:document:9'}, 'query': '등록금'}),
        ('knu_documents_lookup', {'scope': {'type':'curriculum','admission_year':2022}}),
    ):
        schema = mcp_tools[name]['inputSchema']
        assert chat_tools[name]['description'] == mcp_tools[name]['description']
        assert chat_tools[name]['parameters'] == schema
        assert 'operation' not in schema['properties'] and 'arguments' not in schema['properties']
        jsonschema.Draft202012Validator.check_schema(schema)
        jsonschema.validate(payload, schema)
        DOCUMENT_TOOL_ARGUMENTS[name].validate_python(payload)


async def _answer(chat, transport, question, student_id='202200123'):
    account = {'provider': 'openai', 'model': 'fixture', 'secret': {'api_key': 'test'}}
    if transport == 'chat_completions':
        account = {'provider': 'lmstudio', 'model': 'fixture', 'base_url': 'http://unused'}
    return await chat._agent_answer(student_id, question, [], account)


def _provider(monkeypatch,chat,transport,steps,requests,model_server,final_text="조건에 맞는 공지는 47개입니다."):
    model_server.observe=lambda body:requests.append(body)
    for index,step in enumerate(steps,1):
        calls=step if isinstance(step,list)else[step]
        if transport=='responses':
            output=([{'type':'function_call','call_id':f'{index}-{i}','name':name,'arguments':json.dumps(arguments)}
                for i,(name,arguments)in enumerate(calls)]if calls[0][0]else
                [{'type':'message','content':[{'type':'output_text','text':final_text}]}])
            model_server.replies.append({'type':'response.completed','response':{'status':'completed','output':output}})
        else:
            message=({'tool_calls':[{'index':i,'id':f'{index}-{i}','type':'function','function':{'name':name,'arguments':json.dumps(arguments)}}
                for i,(name,arguments)in enumerate(calls)]}if calls[0][0]else{'content':final_text})
            model_server.replies.append({'choices':[{'delta':message,'finish_reason':'tool_calls'if calls[0][0]else'stop'}]})


@pytest.mark.parametrize('transport',['responses','chat_completions'])
def test_first_model_request_contains_all_document_tools_and_can_query_directly(monkeypatch,transport,model_server):
    from interfaces.http.client import chat
    from interfaces.mcp import server
    monkeypatch.setattr(server,'get_user',lambda student:{'student_id':student,'major':'컴퓨터공학과','year':1})
    scans=[]
    def scan(*args,**kwargs):
        scans.append((args,kwargs));return {'total':47,'items':[]}
    monkeypatch.setattr(server,'list_content_for_scan',scan)
    requests=[]
    steps=[('knu_documents_lookup',{'limit':0,'scope':{'type':'notice','categories':['장학']}}),(None,{})]
    _provider(monkeypatch,chat,transport,steps,requests,model_server)
    answer=asyncio.run(_answer(chat,transport,'장학 공지 몇 개야?'))
    assert '47개' in answer and len(requests)==2 and len(scans)==1
    assert scans[0][1]=={'count_only':True}
    names = {tool.get('function', tool)['name'] for tool in requests[0]['tools']}
    assert len(names) == 13 and set(DOCUMENT_TOOL_ARGUMENTS) <= names
    assert 'knu_documents' not in names
    assert 'limit' in _definition(requests[0], 'knu_documents_lookup')['parameters']['properties']
    actual_input = requests[1]['input' if transport == 'responses' else 'messages']
    output = next(m.get('output', m.get('content')) for m in actual_input
                  if m.get('type') == 'function_call_output' or m.get('role') == 'tool')
    assert json.loads(output)['total'] == 47


def test_chat_reads_lms_courses_and_remaining_lectures_as_distinct_results(monkeypatch, model_server):
    from interfaces.http.client import chat
    from interfaces.mcp import server

    student = '202200123'
    courses = [{'course_id': 7, 'course_name': '자료구조'}]
    lecture = {'task_type': 'lecture', 'title': '자료구조 8주차', 'is_done': False, 'course_name': '자료구조'}
    reads = []
    monkeypatch.setattr(server, 'get_lms_courses', lambda student_id: reads.append(student_id) or courses)
    now = int(time.time() * 1000)
    monkeypatch.setattr(server, 'get_lms_todo_snapshot', lambda _: {
        'items': [lecture], 'source': 'app_todo', 'synced_at': now,
        'lms_observed_at': now, 'portal_reports_observed_at': now,
    })
    requests = []
    _provider(monkeypatch, chat, 'responses', [
        [('knu_student_data_get', {'section': 'courses'}), ('knu_tasks_list', {'status': 'pending'})],
        (None, {}),
    ], requests, model_server, final_text='수강 과목은 자료구조, 남은 강의는 자료구조 8주차입니다.')

    answer = asyncio.run(_answer(chat, 'responses', '수강 과목과 남은 강의를 알려줘', student))
    assert reads == [student] and '자료구조 8주차' in answer
    results = {item['call_id']: json.loads(item['output']) for item in requests[1]['input']
               if item.get('type') == 'function_call_output'}
    assert results['1-0'] == {'status': 'ok', 'section': 'courses', 'data': courses}
    assert results['1-1']['tasks'] == [{**lecture, 'due_date': None}]


@pytest.mark.parametrize('transport',['responses','chat_completions'])
def test_direct_curriculum_keeps_profile_defaults(monkeypatch,transport,model_server):
    from interfaces.http.client import chat
    from interfaces.mcp import server
    monkeypatch.setattr(server,'get_user',lambda student:{'student_id':student,'major':'컴퓨터공학과','year':1})
    reads=[]
    monkeypatch.setattr(server,'get_curriculum_pages',lambda dept,year,**kw:reads.append((dept,year)) or
        {'status':'ok','pages':[{'content_id':15,'content':'교과과정 페이지 전문','page_number':5}]})
    requests=[]
    steps=[('knu_documents_lookup',{'scope':{'type':'curriculum'}}),(None,{})]
    _provider(monkeypatch,chat,transport,steps,requests,model_server)
    asyncio.run(_answer(chat,transport,'내 교과과정'))
    assert reads==[('컴퓨터공학과',2022)]
    assert len(requests) == 2
    schema = _definition(requests[0], 'knu_documents_lookup')['parameters']
    props = schema['properties']['scope']['properties']
    assert 'admission_year' in props and not {'query','include_items'} & props.keys()


@pytest.mark.parametrize('transport',['responses','chat_completions'])
def test_guessed_or_mixed_arguments_never_reach_database(monkeypatch,transport,model_server):
    from interfaces.http.client import chat
    from interfaces.mcp import server
    scans=[]
    monkeypatch.setattr(server, 'get_user', lambda _: {'major': '컴퓨터공학과'})
    monkeypatch.setattr(server,'list_content_for_scan',lambda *args,**kw:scans.append(True) or {'total':47,'items':[]})
    requests=[]
    steps=[('knu_documents',{'operation':'list'}),
           ('knu_documents_lookup',{'arguments':'{}'}),
           ('knu_documents_lookup',{'query':'등록금'}),
           ('knu_documents_lookup',{'limit':0}),(None,{})]
    _provider(monkeypatch,chat,transport,steps,requests,model_server)
    answer=asyncio.run(_answer(chat,transport,'장학 공지 몇 개야?'))
    assert len(scans)==1 and '47개' in answer


@pytest.mark.parametrize('transport',['responses','chat_completions'])
def test_executor_routing_preserves_authenticated_principal(monkeypatch,transport,model_server):
    from interfaces.http.client import chat
    from interfaces.mcp import server
    principals=[]
    def profile(principal):
        principals.append(principal)
        return {'major':'컴퓨터공학과','year':1}
    monkeypatch.setattr(server,'_profile_for_principal',profile)
    monkeypatch.setattr(server,'list_content_for_scan',lambda *args,**kw:{'total':47,'items':[]})
    requests=[]
    _provider(monkeypatch,chat,transport,[('knu_documents_lookup',{'limit':0}),(None,{})],requests,model_server)
    asyncio.run(_answer(chat,transport,'장학 공지 몇 개야?'))
    assert principals==['portal:202200123']
    assert server._MCP_PRINCIPAL.get() is None


def test_executor_failure_also_restores_the_authenticated_principal():
    from interfaces.http.client import chat
    from interfaces.mcp import server
    from fastmcp.exceptions import ToolError
    class BrokenTool:
        async def run(self,arguments):
            assert server._MCP_PRINCIPAL.get()=='portal:202200123'
            raise ToolError('test lookup failed')
    with pytest.raises(ToolError):
        asyncio.run(chat._run_tool_call({'knu_documents_lookup':BrokenTool()},
            'knu_documents_lookup',{'limit':0},'202200123'))
    assert server._MCP_PRINCIPAL.get() is None


def test_curriculum_multiple_years_keep_explicit_scope_and_shared_budget(monkeypatch):
    from interfaces.mcp import server
    from api.document_contracts import CurriculumLookupArguments
    calls=[]
    def read(department,year,**kwargs):
        calls.append((department,year,kwargs))
        return {'status':'ok','admission_year':year,'pages':[{'content_id':year,'content':'가'*1200}],
                'total':1,'returned':1,'next_offset':None,'text_chars':1200}
    monkeypatch.setattr(server,'get_curriculum_pages',read)
    args=CurriculumLookupArguments(admission_years=[2025,2026],max_chars=5000)
    result=asyncio.run(server._curriculum_documents(args,{'department':'컴퓨터공학과','profile_admission_year':2022}))
    assert [call[1] for call in calls]==[2025,2026]
    assert [call[2]['max_chars'] for call in calls]==[5000,5000]
    assert result['requested_years']==result['found_years']==[2025,2026]
    assert not result['missing_years'] and not result['pending_years']
    assert result['coverage_complete'] and result['returned']==2
    assert [p['queried_admission_year'] for p in result['pages']]==[2025,2026]


def test_curriculum_missing_is_distinct_from_unread_budget(monkeypatch):
    from interfaces.mcp import server
    from api.document_contracts import CurriculumLookupArguments
    calls=[]
    def read(department,year,**kwargs):
        calls.append(year)
        return {'status':'ok','admission_year':year,'pages':[{'content_id':year,'content':'가'*2500}],
                'total':1,'returned':1,'next_offset':None,'text_chars':2500}
    monkeypatch.setattr(server,'get_curriculum_pages',read)
    args=CurriculumLookupArguments(admission_years=[2025,2026],max_chars=3000)
    result=asyncio.run(server._curriculum_documents(args,{'department':'컴퓨터공학과','profile_admission_year':2022}))
    assert calls==[2025,2026] and result['found_years']==[2025]
    assert result['pending_years']==[2026] and result['missing_years']==[]
    assert not result['coverage_complete'] and result['next_queries']==[{'admission_year':2026,'offset':0}]
    monkeypatch.setattr(server,'get_curriculum_pages',lambda *a,**kw:{'status':'not_found','pages':[],'total':0,'text_chars':0})
    result=asyncio.run(server._curriculum_documents(args,{'department':'컴퓨터공학과','profile_admission_year':2022}))
    assert result['status']=='not_found' and result['missing_years']==[2025,2026] and not result['pending_years']


@pytest.mark.parametrize('fields',[
    {'admission_year':2025,'admission_years':[2026]},
    {'admission_years':[2025,2025]}, {'admission_years':[1899]}, {'admission_years':list(range(1900,2001))},
])
def test_curriculum_year_scopes_reject_ambiguous_or_unbounded_requests(fields):
    from pydantic import ValidationError
    from api.document_contracts import CurriculumLookupArguments
    with pytest.raises(ValidationError):CurriculumLookupArguments(**fields)



def test_curriculum_remaining_token_budget_does_not_report_unread_as_missing():
    from interfaces.mcp.server import _fit_curriculum_evidence
    result={'status':'ok','requested_years':[2025,2026],'found_years':[2025,2026],
        'missing_years':[],'pending_years':[],'next_queries':[],'coverage_complete':True,
        'pages':[{'content_id':1,'queried_admission_year':2025,'content':'a'*1000},
                 {'content_id':2,'queried_admission_year':2026,'content':'b'*1000}]}
    async def fits(value):return sum(len(p['content']) for p in value['pages'])<=1200
    read=asyncio.run(_fit_curriculum_evidence(result,fits))
    assert read['found_years']==[2025] and read['pending_years']==[2026]
    assert read['missing_years']==[] and not read['coverage_complete']
    assert read['omitted_pages'][0]['content_id']==2
    assert read['next_queries']==[{'admission_year':2026,'offset':0}]
