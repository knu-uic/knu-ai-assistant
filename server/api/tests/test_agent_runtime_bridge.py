"""First-party Python -> real Node worker -> scripted HTTP provider integration."""
import asyncio
import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from types import SimpleNamespace

import pytest
from fastapi import HTTPException


@pytest.fixture
def model_server(monkeypatch,tmp_path):
    from api import chat_context
    from api import runtime_settings
    monkeypatch.setenv('KNU_MANAGER_SETTINGS_PATH',str(tmp_path/'settings.json'))
    requests=[]
    replies=[]
    fixture=SimpleNamespace(replies=replies,requests=requests,root=tmp_path,observe=None,tokenize=None)
    class Handler(BaseHTTPRequestHandler):
        def log_message(self,*args):pass
        def do_POST(self):
            body=json.loads(self.rfile.read(int(self.headers['content-length'])))
            requests.append({'path':self.path,'headers':{k.lower():v for k,v in self.headers.items()},'body':body})
            if self.path.endswith(('/tokenize','/responses/input_tokens')):
                value=fixture.tokenize(body) if fixture.tokenize else None
                self.send_response(200 if value is not None else 404)
                self.send_header('content-type','application/json');self.end_headers()
                self.wfile.write(json.dumps(value or {}).encode());return
            if fixture.observe:fixture.observe(body)
            value=replies.pop(0)
            self.send_response(200)
            self.send_header('content-type','text/event-stream')
            self.end_headers()
            self.wfile.write(('data: '+json.dumps(value,ensure_ascii=False)+'\n\n').encode())
    server=ThreadingHTTPServer(('127.0.0.1',0),Handler)
    thread=threading.Thread(target=server.serve_forever,daemon=True);thread.start()
    original=chat_context.credentials
    def credentials(account):
        _,headers=original(account)
        return f'http://127.0.0.1:{server.server_port}/v1',headers
    async def window(*args,**kwargs):return 65536
    monkeypatch.setattr(chat_context,'credentials',credentials)
    monkeypatch.setattr(chat_context,'context_window',window)
    yield fixture
    server.shutdown();server.server_close();thread.join()


def final(text):return {'choices':[{'delta':{'content':text},'finish_reason':'stop'}]}
def call(name,args=None):return {'choices':[{'delta':{'tool_calls':[{'index':0,'id':'c1','type':'function','function':{'name':name,'arguments':json.dumps(args or {})}}]},'finish_reason':'tool_calls'}]}


def test_lmstudio_official_sdk_crosses_the_python_node_websocket_boundary(monkeypatch,tmp_path):
    import socket,time
    import uvicorn
    from fastapi import FastAPI,WebSocket,WebSocketDisconnect,Request
    from fastapi.responses import StreamingResponse
    from api import chat_context
    from adapters.agent_runtime import answer_agent
    rpc=[];generations=[]
    app=FastAPI()
    @app.websocket('/tenant/llm')
    async def sdk(socket:WebSocket):
        await socket.accept()
        try:
            auth=await socket.receive_json()
            assert auth['authVersion']==1
            await socket.send_json({'success':True})
            while True:
                msg=await socket.receive_json()
                if msg.get('type')!='rpcCall':continue
                parameter=msg['parameter'];wrapped=isinstance(parameter,dict)and 'json'in parameter
                if wrapped:parameter=parameter['json']
                rpc.append((msg['endpoint'],parameter))
                result={'formatted':'server formatted prompt'}if msg['endpoint']=='applyPromptTemplate'else{'tokenCount':321}
                await socket.send_json({'type':'rpcResult','callId':msg['callId'],'result':{'json':result}if wrapped else result})
        except WebSocketDisconnect:pass
    @app.post('/tenant/v1/chat/completions')
    async def generate(request:Request):
        generations.append(await request.json())
        response=final('SDK 확인');response['usage']={'prompt_tokens':321,'completion_tokens':1}
        return StreamingResponse(iter(['data: '+json.dumps(response,ensure_ascii=False)+'\n\n']),media_type='text/event-stream')
    sock=socket.socket();sock.bind(('127.0.0.1',0));port=sock.getsockname()[1]
    server=uvicorn.Server(uvicorn.Config(app,log_level='critical',lifespan='off'))
    thread=threading.Thread(target=server.run,kwargs={'sockets':[sock]},daemon=True);thread.start()
    deadline=time.monotonic()+5
    while not server.started and time.monotonic()<deadline:time.sleep(.01)
    assert server.started
    monkeypatch.setenv('KNU_MANAGER_SETTINGS_PATH',str(tmp_path/'settings.json'))
    async def window(*args,**kwargs):return 65536
    monkeypatch.setattr(chat_context,'context_window',window)
    context=chat_context.TurnContext()
    async def forbidden(*args):raise AssertionError('No external tool expected')
    async def run():
        token=chat_context.CURRENT_TURN.set(context)
        try:
            schema={'type':'object','title':'SourceLookup','properties':{'ref':{'type':'string'}},
                    'anyOf':[{'required':['ref']}]}
            definitions=[{'name':'read_source','parameters':schema}]
            return await answer_agent('student','질문',[],{'provider':'lmstudio','model':'selected-model','base_url':f'http://127.0.0.1:{port}/tenant/v1'},
                'Instructions',definitions,forbidden,[],lambda:definitions)
        finally:chat_context.CURRENT_TURN.reset(token)
    try:
        assert asyncio.run(run())=='SDK 확인'
        assert [r[0]for r in rpc]==['applyPromptTemplate','countTokens']
        assert rpc[0][1]['specifier']['query']['identifier']=='selected-model'
        assert rpc[1][1]['inputString']=='server formatted prompt'
        assert len(generations)==1
        assert rpc[0][1]['opts']['toolDefinitions'][0]['function']['parameters']=={
            'type':'object','properties':{'ref':{'type':'string'}}}
        schema=generations[0]['tools'][0]['function']['parameters']
        assert schema['title']=='SourceLookup' and schema['anyOf']==[{'required':['ref']}]
        assert context.stats['tokenCount']['source']=='lmstudio_sdk'
        assert context.stats['tokenCount']['verification']=='matched'
    finally:
        server.should_exit=True;thread.join(5);sock.close()


@pytest.mark.parametrize('supported',[True,False])
def test_vllm_tokenize_preflight_crosses_the_actual_python_node_http_boundary(model_server,supported):
    from adapters.agent_runtime import answer_agent
    from api.chat_context import CURRENT_TURN,TurnContext
    context=TurnContext()
    if supported:model_server.tokenize=lambda body:{'count':321,'max_model_len':65536}
    response=final('계산 확인');response['usage']={'prompt_tokens':321,'completion_tokens':1}
    model_server.replies.append(response)
    async def forbidden(*args):raise AssertionError('No external tool should run')
    async def run():
        token=CURRENT_TURN.set(context)
        try:
            return await answer_agent('student','질문',[],
                {'provider':'vllm','model':'fixture','base_url':'http://unused'},'Instructions',[],forbidden,[],lambda:[])
        finally:CURRENT_TURN.reset(token)
    assert asyncio.run(run())=='계산 확인'
    assert [r['path']for r in model_server.requests]==['/tokenize','/v1/chat/completions']
    assert model_server.requests[0]['body']['messages']==model_server.requests[1]['body']['messages']
    count=context.stats['tokenCount']
    if supported:assert count=={'inputTokens':321,'source':'vllm_tokenize','verification':'matched','actualInputTokens':321}
    else:assert count=={'source':'estimated','reason':'http_404'}


def test_openai_responses_preflight_uses_same_input_and_tools(model_server):
    from adapters.agent_runtime import answer_agent
    from api.chat_context import CURRENT_TURN,TurnContext
    context=TurnContext()
    model_server.tokenize=lambda body:{'input_tokens':321}
    model_server.replies.append({'type':'response.completed','response':{'status':'completed',
        'output':[{'type':'message','content':[{'type':'output_text','text':'확인'}]}],
        'usage':{'input_tokens':321,'output_tokens':1}}})
    definitions=[{'name':'read_record','description':'Read one original record','parameters':{
        'type':'object','properties':{'ref':{'type':'string'}}}}]
    async def run():
        token=CURRENT_TURN.set(context)
        try:
            return await answer_agent('student','질문',[],{'provider':'openai','model':'gpt-5.4',
                'secret':{'api_key':'test-key'}},'Instructions',definitions,None,[],lambda:definitions)
        finally:CURRENT_TURN.reset(token)
    assert asyncio.run(run())=='확인'
    preflight,generation=model_server.requests
    assert [r['path']for r in model_server.requests]==['/v1/responses/input_tokens','/v1/responses']
    assert preflight['body']=={key:generation['body'][key]for key in ('model','input','instructions','tools','reasoning')}
    assert context.stats['tokenCount']=={'inputTokens':321,'source':'openai_input_tokens',
        'verification':'matched','actualInputTokens':321}


def test_tool_lifecycle_and_native_reasoning_summary_cross_the_worker_boundary(model_server):
    from adapters.agent_runtime import answer_agent
    from api.chat_context import CURRENT_TURN, TurnContext
    events = []

    async def emit(event):
        events.append(event)

    async def execute(name, arguments, fits):
        assert name == "documents_read"
        return {"value": {"answer": "서울"}, "images": []}

    context = TurnContext(conversation_id="timeline-order", request_id="timeline-request", on_event=emit, reasoning_effort="low")
    definitions = [{"name": "documents_read", "parameters": {"type": "object", "properties": {}}}]
    model_server.tokenize = lambda body: {"input_tokens": 321}
    model_server.replies.extend([
        {"type": "response.completed", "response": {"status": "completed", "output": [
            {"type": "reasoning", "summary": [{"type": "summary_text", "text": "원문을 확인할 계획입니다."}]},
            {"type": "message", "id": "preface", "phase": "commentary",
             "content": [{"type": "output_text", "text": "원문을 확인하겠습니다."}]},
            {"type": "function_call", "call_id": "c1", "name": "documents_read", "arguments": "{}"},
        ]}},
        {"type": "response.completed", "response": {"status": "completed", "output": [
            {"type": "message", "id": "partial", "phase": "partial_answer",
             "content": [{"type": "output_text", "text": "위치를 확인했어요."}]},
            {"type": "message", "id": "final", "phase": "final_answer",
             "content": [{"type": "output_text", "text": "서울입니다."}]},
        ]}},
    ])

    async def run(ctx):
        token = CURRENT_TURN.set(ctx)
        try:
            return await answer_agent("student", "장소는?", [], {"provider": "openai", "model": "gpt-5.4",
                "secret": {"api_key": "test-key"}}, "Instructions", definitions, execute, ["documents_read"], lambda: definitions)
        finally:
            CURRENT_TURN.reset(token)

    assert asyncio.run(run(context)) == "서울입니다."
    activity = [e for e in events if e["type"].startswith(("tool.", "reasoning.summary."))]
    assert [e["type"] for e in activity] == ["reasoning.summary.delta", "tool.started", "tool.completed"]
    assert activity[0]["text"] == "원문을 확인할 계획입니다."
    assert activity[1]["name"] == "documents_read" and activity[1]["id"] == activity[2]["id"]
    assert activity[1]["text_before"] == "원문을 확인하겠습니다."
    assert context.tool_activity == [{"id": activity[1]["id"], "label": "문서 원문 읽기", "status": "completed",
                                      "text_before": "원문을 확인하겠습니다."}]
    timeline = context.timeline.finish(context.final_item_id)
    assert [item['type'] for item in timeline] == ['text', 'tool_started', 'tool_finished', 'text', 'final_answer']
    assert [item['phase'] for item in timeline if item['type'] == 'text'] == ['commentary', 'partial_answer']
    assert timeline[1]['id'] == timeline[2]['id'] == activity[1]['id']
    assert timeline[-1]['id'].endswith(':final')
    retry = TurnContext(conversation_id=context.conversation_id, request_id=context.request_id)
    assert asyncio.run(run(retry)) == "서울입니다."
    assert retry.timeline.finish(retry.final_item_id) == timeline
    generations = [r for r in model_server.requests if r["path"].endswith("/responses")]
    assert len(generations) == 2
    assert generations[0]["body"]["reasoning"] == generations[1]["body"]["reasoning"] == {
        "effort": "low", "summary": "auto",
    }


def test_gemini_counts_the_native_request_and_replays_signed_tool_calls():
    import subprocess
    from pathlib import Path
    engine=Path(__file__).resolve().parents[1]/'shared/agent_runtime'
    script=r"""
import {strict as assert} from 'node:assert';
import {ModelProvider} from './provider.mjs';
const requests=[];
const sse=value=>new Response('data: '+JSON.stringify(value)+'\n\n',
  {headers:{'Content-Type':'text/event-stream'}});
const p=new ModelProvider({model:'gemini-3.1-flash-lite',tokenization:'google',
  baseUrl:'https://generativelanguage.googleapis.com/v1beta/openai',headers:{Authorization:'Bearer fixture-key'},
  options:{reasoning_effort:'low'}, reasoningSummaries:true,
  async fetchImpl(url,options){
    requests.push({url,body:JSON.parse(options.body),headers:options.headers});
    const round=Math.ceil(requests.length/2), count=round*123;
    if(url.endsWith(':countTokens'))return Response.json({totalTokens:count});
    const parts=round===1?[{functionCall:{id:'c1',name:'lookup',args:{id:'R1'}},thoughtSignature:'signed'}]
      :[{thought:true,text:'요약'},{text:'답변'}];
    const actual=count+(round===1?0:7);
    return sse({candidates:[{content:{role:'model',parts},finishReason:'STOP'}],
      usageMetadata:{promptTokenCount:actual,candidatesTokenCount:5,thoughtsTokenCount:7,totalTokenCount:actual+12}});
  }});
const messages=[{role:'system',content:'Instructions'},{role:'user',content:'질문'}];
const tools=[{type:'function',function:{name:'lookup',parameters:{type:'object',properties:{id:{type:'string'}}}}}];
const summaries=[];
const onReasoningSummary=text=>summaries.push(text);
assert.equal((await p.countInputTokens({messages,tools,showSummary:true})).count,123);
const first=await p.complete({messages,tools,onReasoningSummary});
assert.equal(first.finishReason,'tool_calls');
messages.push({role:'assistant',content:first.text,tool_calls:first.toolCalls,_responseItems:first.responseItems},
  {role:'tool',tool_call_id:'c1',content:'{"answer":42}'},
  {role:'user',content:[{type:'image_url',image_url:{url:'data:image/png;base64,AA=='}}]});
assert.deepEqual(await p.countInputTokens({messages,tools,showSummary:true}),
  {count:253,source:'gemini_count_tokens_plus_reported_thoughts'});
const second=await p.complete({messages,tools,onReasoningSummary});
assert.equal(second.text,'답변');
assert.deepEqual(summaries,['요약']);
assert.deepEqual(second.tokenCountVerification,{status:'matched',counted:253,actual:253});
assert.equal(second.usage.completion_tokens,12);
for(let index=0;index<requests.length;index+=2){
  const [preflight,generation]=requests.slice(index,index+2);
  assert.equal(preflight.headers['x-goog-api-key'],'fixture-key');
  assert.equal(generation.body.generationConfig.thinkingConfig.includeThoughts,true);
  assert.deepEqual(preflight.body.generateContentRequest,{model:'models/gemini-3.1-flash-lite',...generation.body});
}
const parts=requests[3].body.contents.flatMap(message=>message.parts);
assert.equal(parts.find(part=>part.functionCall).thoughtSignature,'signed');
assert.equal(parts.find(part=>part.functionResponse).functionResponse.id,'c1');
assert.deepEqual(parts.at(-1),{inlineData:{mimeType:'image/png',data:'AA=='}});
"""
    subprocess.run(['node','--input-type=module','-e',script],cwd=engine,check=True)


def test_long_first_message_is_measured_archived_and_compacted_before_answer(model_server):
    from adapters.agent_runtime import answer_agent
    from api.chat_context import CURRENT_TURN,TurnContext
    context=TurnContext()
    request='Review these observations.\n'+'a'*16000+'\nexact-marker-7419\n'+'b'*16000+'\nWhat is the marker?'
    def tokenize(body):
        return {'count':57000 if any(m['content']==request for m in body['messages']) else 2300}
    main_requests=[]
    def observe(body):
        assert all(m['content']!=request for m in body['messages'])
        if not body.get('tools'):
            result=final('The relevant exact marker is available in the original request.')
        elif not main_requests:
            main_requests.append(body)
            assert 'What is the marker?' in body['messages'][-1]['content']
            assert 'exact-marker-7419' not in body['messages'][-1]['content']
            archive=next(model_server.root.glob('agent-sessions/*/*/originals/*.json'))
            assert json.loads(archive.read_text())['content']==request
            result=call('context_recall',{'operation':'read','ref':archive.stem,'path':['content'],
                'offset':request.index('exact-marker-7419'),'max_chars':17})
        else:
            assert json.loads(body['messages'][-1]['content'])['text']=='exact-marker-7419'
            result=final('exact-marker-7419')
        result['usage']={'prompt_tokens':2300,'completion_tokens':15}
        model_server.replies.append(result)
    model_server.tokenize=tokenize
    model_server.observe=observe
    async def run():
        token=CURRENT_TURN.set(context)
        try:
            return await answer_agent('student',request,[],{'provider':'vllm','model':'fixture',
                'base_url':'http://unused'},'Instructions',[],None,[],lambda:[])
        finally:CURRENT_TURN.reset(token)
    assert asyncio.run(run())=='exact-marker-7419'
    assert model_server.requests[0]['path']=='/tokenize'
    assert model_server.requests[1]['path']=='/tokenize'
    assert context.stats['compactions']==1


def test_opt_in_review_uses_real_worker_and_isolated_roles(model_server):
    from adapters.agent_runtime import answer_agent
    model_server.replies.extend([
        final(json.dumps({'units':[{'id':'U1','observation':'설정값','quote':'window=65536'}],
            'findings':[{'claim':'설정값이 있다','evidence':[{'unit_id':'U1','quote':'window=65536'}]}], 'limitations':[]})),
        call('review_read_findings'),final(json.dumps({'accepted_ids':['F1'],'issues':[]})),
        call('review_read_findings'),
        final(json.dumps({'answer':'설정값이 있다. [F1]','finding_ids':['F1']})),
    ])
    async def forbidden(*args):raise AssertionError('Parent tool execution must not leak into child')
    answer=asyncio.run(answer_agent('20260001','설정 검토',[SimpleNamespace(role='user',content='PRIVATE old history')],
        {'provider':'lmstudio','model':'fixture','base_url':'http://unused'},'PRIVATE parent instructions',[],forbidden,[],lambda:[],
        source_review={'sources':[{'id':'config','text':'window=65536'}]}))
    assert 'config:1'in answer
    assert len(model_server.requests)==5
    assert all('PRIVATE'not in json.dumps(r['body'])for r in model_server.requests)
    assert not model_server.requests[0]['body'].get('tools')
    assert all([t['function']['name']for t in r['body']['tools']]==['review_read_source','review_read_findings','context_recall']for r in model_server.requests[1:])


def test_sequential_reviews_share_a_conversation_without_sharing_job_state(model_server):
    from adapters.agent_runtime import answer_agent
    from api.chat_context import CURRENT_TURN,TurnContext
    for text in ['window=65536','window=131072']:
        model_server.replies.extend([
            final(json.dumps({'units':[{'id':'U1','observation':'설정값','quote':text}],
                'findings':[{'claim':'설정값','evidence':[{'unit_id':'U1','quote':text}]}],'limitations':[]})),
            call('review_read_findings'),final(json.dumps({'accepted_ids':['F1'],'issues':[]})),
            call('review_read_findings'),final(json.dumps({'answer':'설정 확인 [F1]','finding_ids':['F1']})),
        ])
    async def forbidden(*args):raise AssertionError('Parent tool must not run')
    async def run():
        context=TurnContext(conversation_id='one-conversation',request_id='first-review')
        token=CURRENT_TURN.set(context)
        async def review(question,text):
            return await answer_agent('20260001',question,[],
                {'provider':'lmstudio','model':'fixture','base_url':'http://unused'},'parent',[],forbidden,[],lambda:[],
                source_review={'sources':[{'id':'config','text':text}]})
        try:
            first=await review('첫 번째 자료 검토','window=65536')
            assert 'window=65536'in first and len(model_server.requests)==5
            assert await review('첫 번째 자료 검토','window=65536')==first
            assert len(model_server.requests)==5
            context.request_id='second-review'
            second=await review('두 번째 자료 검토','window=131072')
            assert 'window=131072'in second and 'window=65536'not in second
            assert len(model_server.requests)==10
        finally:CURRENT_TURN.reset(token)
    asyncio.run(run())
    states=[json.loads(p.read_text())for p in model_server.root.rglob('state.json')]
    assert len([s for s in states if 'batches'in s])==2


def test_review_verifier_recovers_rejected_worker_evidence_through_actual_node_worker(model_server):
    from adapters.agent_runtime import answer_agent
    worker={'units':[{'id':'U1','observation':'설정','quote':'window=65536'}],
        'findings':[{'claim':'설정값','evidence':[{'unit_id':'U1','quote':'invented condition'}]}],'limitations':[]}
    model_server.replies.extend([
        final(json.dumps(worker)),final(json.dumps(worker)),
        call('review_read_findings'),call('review_read_source',{'unit_id':'U1','max_chars':12000}),
        final(json.dumps({'accepted_ids':[],'recovered_findings':[{'claim':'원문 설정','evidence':[{'unit_id':'U1','quote':'window=65536'}]}],'issues':[]})),
        call('review_read_findings'),final(json.dumps({'answer':'원문 설정을 확인했습니다. [F2]','finding_ids':['F2']})),
    ])
    async def forbidden(*args):raise AssertionError('No parent tool should run')
    answer=asyncio.run(answer_agent('20260001','설정 검토',[],
        {'provider':'lmstudio','model':'fixture','base_url':'http://unused'},'parent',[],forbidden,[],lambda:[],
        source_review={'sources':[{'id':'config','text':'window=65536'}]}))
    assert '[F2]'in answer and 'invented condition'not in answer
    delivered=[m for m in model_server.requests[4]['body']['messages']if m['role']=='tool'and m.get('name')=='review_read_source']
    assert json.loads(delivered[0]['content'])['text']=='window=65536'
    workflows=[json.loads(p.read_text())for p in model_server.root.rglob('state.json')]
    state=next(s for s in workflows if 'batches'in s)
    assert state['tasks']['worker-1']['report_valid']is False
    assert state['recovery_receipts'][0]['agent_id']=='verifier'


@pytest.mark.real_auth
def test_only_authenticated_students_credentials_reach_real_worker(monkeypatch,model_server):
    from fastapi.testclient import TestClient
    from api.deps import create_portal_access_token
    from api.main import app
    from interfaces.http.client import chat
    seen=[]
    async def account(student_id,*args):
        seen.append(student_id)
        return {'provider':'lmstudio','model':'fixture','base_url':'http://unused','api_key':'key-'+student_id}
    async def catalog():return [],{}
    monkeypatch.setattr(chat,'get_account',account);monkeypatch.setattr(chat,'_tool_catalog',catalog)
    model_server.replies.extend([final('ok'),final('ok')])
    with TestClient(app)as client:
        for student in ['20260001','20260002']:
            response=client.post('/api/chat',json={'question':'안녕'},headers={'Authorization':'Bearer '+create_portal_access_token(student)})
            assert response.status_code==200,response.text
            assert response.json()['answer']=='ok'
    assert seen==['20260001','20260002']
    assert [r['headers']['authorization']for r in model_server.requests]==['Bearer key-20260001','Bearer key-20260002']


def test_student_tool_binding_and_nested_fit_use_actual_worker(monkeypatch,model_server):
    from interfaces.http.client import chat
    from interfaces.mcp.server import _MCP_PRINCIPAL
    from common_tools.document_read import READ_RESULT_FITS
    principals=[]
    class Tool:
        annotations=SimpleNamespace(readOnlyHint=True)
        async def run(self,arguments):
            principals.append(_MCP_PRINCIPAL.get())
            assert await READ_RESULT_FITS.get()({'text':'original evidence'})
            return SimpleNamespace(structured_content={'text':'original evidence'},content=[])
    async def catalog():return [{'name':'read','parameters':{'type':'object'}}],{'read':Tool()}
    monkeypatch.setattr(chat,'_tool_catalog',catalog)
    model_server.replies.extend([call('read'),final('원문 확인')])
    assert asyncio.run(chat._agent_answer('20260001','자료 확인',[],{'provider':'lmstudio','model':'fixture','base_url':'http://unused'}))=='원문 확인'
    assert principals==['portal:20260001'] and _MCP_PRINCIPAL.get()is None
    assert 'original evidence'in model_server.requests[1]['body']['messages'][-1]['content']
    assert model_server.requests[1]['body']['messages'][-1]['tool_call_id']=='c1'


@pytest.mark.real_auth
def test_pick_chat_reads_an_actual_pdf_and_delivers_page_pixels(monkeypatch, tmp_path, model_server):
    from fastapi.testclient import TestClient
    from api.deps import create_portal_access_token
    from api.document_service import DOCUMENT_SERVICE
    from api.main import app
    from interfaces.http.client import chat
    from interfaces.mcp import server
    from test_common_tools import FileProvider

    monkeypatch.setattr(DOCUMENT_SERVICE, "providers", {"knu": FileProvider(tmp_path)})

    async def account(_student):
        return {"provider": "lmstudio", "model": "fixture", "base_url": "http://unused"}

    async def search(*_):
        return {"status": "ok", "attachments": [{"file_ref": "knu:file:source.pdf"}]}

    monkeypatch.setattr(chat, "get_account", account)
    monkeypatch.setattr(server, "_search_documents", search)
    monkeypatch.setattr(server, "_profile_for_principal", lambda _: {})
    model_server.replies.extend([
        call("knu_documents_search", {"query": "첨부 문서"}),
        call("documents_read", {"file_ref": "knu:file:source.pdf", "scope": "attachment"}),
        call("documents_get_pages", {"file_ref": "knu:file:source.pdf", "page_start": 1}),
        final("첨부 원문과 페이지를 확인했어요."),
    ])
    with TestClient(app) as client:
        response = client.post("/api/chat", json={"question": "첨부 원문과 페이지를 확인해줘"},
                               headers={"Authorization": "Bearer " + create_portal_access_token("20260001")})
    assert response.status_code == 200, response.text
    assert "knu:file:source.pdf" in model_server.requests[1]["body"]["messages"][-1]["content"]
    assert "Uploaded document" in model_server.requests[2]["body"]["messages"][-1]["content"]
    image = model_server.requests[3]["body"]["messages"][-1]["content"][-1]
    assert image["image_url"]["url"].startswith("data:image/png;base64,iVBOR")


def test_empty_answer_rejected_by_shared_engine(monkeypatch,model_server):
    from interfaces.http.client import chat
    async def catalog():return [],{}
    monkeypatch.setattr(chat,'_tool_catalog',catalog);model_server.replies.append(final(''))
    with pytest.raises(HTTPException,match='empty answer'):
        asyncio.run(chat._agent_answer('20260001','안녕',[],{'provider':'lmstudio','model':'fixture','base_url':'http://unused'}))


@pytest.mark.parametrize('response,code,origin', [
    (final(''), 'MODEL_EMPTY_RESPONSE', 'provider_output'),
    ({'choices':[{'delta':{'content':'partial'},'finish_reason':'content_filter'}]},
     'PROVIDER_GENERATION_INCOMPLETE', 'provider_output'),
    ({'choices':[{'delta':{'content':'I will read it'},'finish_reason':'tool_calls'}]},
     'PROVIDER_PROTOCOL_ERROR', 'provider_protocol'),
    ({'error':{'code':'out_of_memory','message':'out of memory allocating cache'}},
     'out_of_memory', 'provider_error'),
    ({'choices':[{'delta':{'reasoning':'repeated-fixture-'*300},'finish_reason':'stop'}]},
     'generation_repetition', 'provider_output'),
])
def test_worker_failure_category_survives_the_python_boundary(model_server,response,code,origin):
    from api.chat_context import CURRENT_TURN,TurnContext
    from adapters.agent_runtime import answer_agent
    context=TurnContext()
    async def execute(*args):raise AssertionError('unexpected tool')
    async def run():
        token=CURRENT_TURN.set(context)
        try:
            await answer_agent('student-one','question',[],
                {'provider':'lmstudio','model':'fixture','base_url':'http://unused'},
                '',[],execute,[],lambda:[])
        finally:CURRENT_TURN.reset(token)
    model_server.replies.append(response)
    with pytest.raises(HTTPException):asyncio.run(run())
    assert context.stats['failure']['code']==code
    assert context.stats['failure']['origin']==origin
    assert context.stats['status']=='failed'
    assert len(model_server.requests)==1  # No task-specific retry or extra verification call.


@pytest.mark.parametrize(('partial','separator'), [
    ('The answer has two points. ',''), ('1. Check the facts.\n2.',' '), ('',''),
])
def test_output_limit_recovery_recounts_once_and_commits_one_answer(model_server,partial,separator):
    from adapters.agent_runtime import answer_agent
    from api.chat_context import CURRENT_TURN,TurnContext
    context=TurnContext()
    complete='First, verify the source. Second, state the result.'
    def usage(event):
        return {**event,'usage':{'prompt_tokens':321,'completion_tokens':10}}
    model_server.tokenize=lambda body:{'count':321,'max_model_len':65536}
    model_server.replies.extend([
        usage({'choices':[{'delta':{'content':partial,'reasoning_content':'private thought'},
                           'finish_reason':'length'}]}),
        usage(final(complete)),
    ])
    checked=[]
    async def finalize(answer, originals):
        checked.append(answer)
        return answer
    async def run():
        token=CURRENT_TURN.set(context)
        try:
            return await answer_agent('student','Explain the two points',[],
                {'provider':'vllm','model':'fixture','base_url':'http://unused'},'instructions',
                [],None,[],lambda:[],finalize=finalize)
        finally:CURRENT_TURN.reset(token)
    answer=asyncio.run(run())
    assert answer==partial+separator+complete and checked==[answer]
    preflight,first,recount,recovery=model_server.requests
    assert [r['path'] for r in model_server.requests]==['/tokenize','/v1/chat/completions']*2
    assert preflight['body']['messages']==first['body']['messages']
    assert recount['body']['messages']==recovery['body']['messages']
    assert 'private thought' not in json.dumps(recovery['body'])
    if partial:
        assert recovery['body']['messages'][-2]=={'role':'assistant','content':partial}
        assert 'Continue from the exact endpoint' in recovery['body']['messages'][-1]['content']
    else:
        assert not any(m['role']=='assistant' for m in recovery['body']['messages'])
        assert 'Handle the original request again' in recovery['body']['messages'][0]['content']
    state=json.loads(next(model_server.root.glob('agent-sessions/*/*/state.json')).read_text())
    assert [(m['role'],m['content']) for m in state['messages']]==[
        ('user','Explain the two points'),('assistant',answer)]
    assert context.stats['outputRecovery']==('continue' if partial else 'retry')
    assert context.stats['compactions']==0


def test_two_output_limits_never_finalize_or_execute_a_partial_tool_call(model_server):
    from adapters.agent_runtime import answer_agent
    from api.chat_context import CURRENT_TURN,TurnContext
    context=TurnContext()
    def clipped_call():
        event=call('write_record')
        event['choices'][0]['delta']['tool_calls'][0]['function']['arguments']='{"value":'
        event['choices'][0]['finish_reason']='length'
        return event
    model_server.replies.extend([clipped_call(),clipped_call()])
    async def unexpected(*args):
        pytest.fail('Truncated tool calls and partial answers must never execute or finalize')
    definitions=[{'name':'write_record','parameters':{'type':'object'}}]
    async def run():
        token=CURRENT_TURN.set(context)
        try:
            return await answer_agent('student','Write one record',[],
                {'provider':'ollama','model':'fixture','base_url':'http://unused'},'instructions',
                definitions,unexpected,[],lambda:definitions,finalize=unexpected)
        finally:CURRENT_TURN.reset(token)
    with pytest.raises(HTTPException,match='Incomplete provider generation: length'):
        asyncio.run(run())
    assert len(model_server.requests)==2
    assert context.stats['outputRecovery']=='retry'
    assert context.stats['failure']['outputLimit'] is True


def test_output_continuation_keeps_the_completed_tool_result_and_its_citation(model_server):
    from adapters.agent_runtime import answer_agent
    model_server.replies.extend([
        call('read_notice'),
        {'choices':[{'delta':{'content':'The room is '},'finish_reason':'length'}]},
        final('B102.'),
    ])
    executions=[]
    result={'value':{'room':'B102'},'images':[]}
    async def execute(name,arguments,fits):
        executions.append(name)
        return result
    async def finalize(answer,originals):
        assert originals==[result]
        return answer
    definitions=[{'name':'read_notice','parameters':{'type':'object'}}]
    answer=asyncio.run(answer_agent('student','Which room?',[],
        {'provider':'ollama','model':'fixture','base_url':'http://unused'},'instructions',
        definitions,execute,['read_notice'],lambda:definitions,finalize=finalize))
    assert answer=='The room is B102.' and executions==['read_notice']
    retry=model_server.requests[-1]['body']
    assert 'tools' not in retry
    assert any(message['role']=='tool' and 'B102' in message['content'] for message in retry['messages'])


def test_responses_api_recovers_text_from_the_incomplete_terminal_event(model_server):
    from adapters.agent_runtime import answer_agent
    def output(text):
        return [{'type':'message','content':[{'type':'output_text','text':text}]}]
    model_server.replies.extend([
        {'type':'response.incomplete','response':{'status':'incomplete',
         'incomplete_details':{'reason':'max_output_tokens'},'output':output('Part one. ')}},
        {'type':'response.completed','response':{'status':'completed','output':output('Part two.')}},
    ])
    result=asyncio.run(answer_agent('student','Answer in two parts',[],
        {'provider':'openai','model':'fixture','secret':{'api_key':'fixture-key'}},
        'instructions',[],None,[],lambda:[]))
    assert result=='Part one. Part two.'
    generated=[r['body']for r in model_server.requests if r['path']=='/v1/responses']
    assert len(generated)==2 and generated[1]['input'][-2]['content'][0]['text']=='Part one. '


def test_repeated_selection_guard_keeps_a_policy_category_across_the_real_worker(model_server):
    from api.chat_context import CURRENT_TURN,TurnContext
    from adapters.agent_runtime import answer_agent
    context=TurnContext()
    definitions=[{'name':'search','parameters':{'type':'object'}}]
    executions=[]
    async def execute(name,args,fits):
        executions.append(args)
        return {'value':{'resultCount':0,'results':[]},'images':[]}
    async def run():
        token=CURRENT_TURN.set(context)
        try:
            await answer_agent('student-one','review records',[],
                {'provider':'lmstudio','model':'fixture','base_url':'http://unused'},
                '',definitions,execute,['search'],lambda:definitions)
        finally:CURRENT_TURN.reset(token)
    for index in range(5):
        response=call('search',{'query':'absent'})
        response['choices'][0]['delta']['tool_calls'][0]['id']=f'repeated-{index}'
        model_server.replies.append(response)
    with pytest.raises(HTTPException):asyncio.run(run())
    assert len(executions)==5 and len(model_server.requests)==5
    assert context.stats['failure']['code']=='AGENT_REPEATED_TOOL_CALLS'
    assert context.stats['failure']['origin']=='agent_policy'
    assert context.stats['status']=='failed'
    for request in model_server.requests[1:]:
        assert json.loads(request['body']['messages'][-1]['content'])['resultCount']==0
    assert json.loads(model_server.requests[3]['body']['messages'][-1]['content'])['_agent_loop_notice']['count']==3


def test_read_loop_warning_allows_the_model_to_finish_through_the_real_worker(model_server):
    from adapters.agent_runtime import answer_agent
    definitions=[{'name':'search','parameters':{'type':'object'}}]
    executions=[]
    async def execute(name,args,fits):
        executions.append(args)
        return {'value':{'resultCount':0,'results':[]},'images':[]}
    for index in range(3):
        response=call('search',{'query':'absent'})
        response['choices'][0]['delta']['tool_calls'][0]['id']=f'repeated-{index}'
        model_server.replies.append(response)
    model_server.replies.append(final('원문 검색 결과가 없습니다.'))
    reply=asyncio.run(answer_agent('student-one','review records',[],
        {'provider':'lmstudio','model':'fixture','base_url':'http://unused'},
        '',definitions,execute,['search'],lambda:definitions))
    assert reply=='원문 검색 결과가 없습니다.'
    assert len(executions)==3 and len(model_server.requests)==4
    assert json.loads(model_server.requests[-1]['body']['messages'][-1]['content'])['_agent_loop_notice']['count']==3


def test_automatic_compaction_and_exact_source_recovery_through_the_python_worker(model_server):
    """Scripted provider checks the real bridge; it does not assess model intelligence."""
    from api.chat_context import CURRENT_TURN,TurnContext
    from adapters.agent_runtime import answer_agent
    context=TurnContext()
    definitions=[{'name':'read_record','description':'Read one original record.',
                  'parameters':{'type':'object','properties':{'index':{'type':'integer'}}}}]
    executed=[]
    steps=0
    summaries=0
    def observe(body):
        nonlocal steps,summaries
        if not body.get('tools'):
            summaries+=1
            assert 'max_tokens' not in body and 'max_output_tokens' not in body
            model_server.replies.append(final('Earlier records were read. Exact details remain in archived originals.'))
            return
        steps+=1
        if steps<=20:
            response=call('read_record',{'index':steps})
            # Assistant conversation also grows, so semantic compaction is
            # required after old tool payloads have first been pruned.
            response['choices'][0]['delta']['content']='Recorded analysis '+str(steps)+' '+'.'*10000
        elif steps==21:
            assert context.stats.get('compactions',0)>0
            assert 'first-source-marker=7419' not in json.dumps(body['messages'])
            response=call('context_recall',{'operation':'search','query':'first-source-marker','tool':'read_record'})
        elif steps==22:
            match=json.loads(body['messages'][-1]['content'])['matches'][0]
            response=call('context_recall',{'operation':'read','ref':match['ref'],'path':match['path'],'max_chars':32})
        else:
            assert json.loads(body['messages'][-1]['content'])['text'].startswith('first-source-marker=7419')
            model_server.replies.append(final('원문에서 7419를 복구했습니다.'))
            return
        response['choices'][0]['delta']['tool_calls'][0]['id']='step-'+str(steps)
        model_server.replies.append(response)
    async def execute(name,args,fits):
        assert name=='read_record'
        executed.append(args['index'])
        prefix='first-source-marker=7419\n' if args['index']==1 else f'record-{args["index"]}\n'
        return {'value':{'text':prefix+'x'*20000},'images':[]}
    async def run():
        token=CURRENT_TURN.set(context)
        try:
            return await answer_agent('student-one','자료를 비교해줘',[],
                {'provider':'lmstudio','model':'fixture','base_url':'http://unused'},
                '',definitions,execute,['read_record'],lambda:definitions)
        finally:CURRENT_TURN.reset(token)
    model_server.observe=observe
    assert asyncio.run(run())=='원문에서 7419를 복구했습니다.'
    assert summaries>0 and executed==list(range(1,21))
    assert context.stats.get('prunings',0)>0


@pytest.mark.parametrize('invalid',[False,True])
def test_images_require_actual_tool_evidence(monkeypatch,model_server,invalid):
    from interfaces.http.client import chat
    class Tool:
        annotations=SimpleNamespace(readOnlyHint=True)
        async def run(self,args):return SimpleNamespace(content=[],structured_content={'related_images':[{'asset_id':42,'description':'위치','url':'/api/notice-assets/42/content'}]})
    async def catalog():return [{'name':'read','parameters':{'type':'object'}}],{'read':Tool()}
    monkeypatch.setattr(chat,'_tool_catalog',catalog)
    draft = '교육 자료입니다.\n\n[그림:42]'
    if invalid:
        draft += '\n\n[그림:999]'
    model_server.replies.extend([call('read'), final(draft)])
    scenario=chat._agent_answer('20260001','사진 보여줘',[],{'provider':'lmstudio','model':'fixture','base_url':'http://unused'})
    assert asyncio.run(scenario) == '교육 자료입니다.\n\n![위치](/api/notice-assets/42/content)'
    delivered=model_server.requests[1]['body']['messages'][-1]['content']
    assert '[그림:42]'in delivered and '/api/notice-assets'not in delivered


def test_session_roots_are_owner_scoped_and_foreign_paths_rejected(monkeypatch,model_server):
    from api.chat_context import CURRENT_TURN,TurnContext
    from adapters.agent_runtime import answer_agent
    async def execute(*args):raise AssertionError('unexpected tool')
    async def run(student,state=None):
        context=TurnContext(state=state);token=CURRENT_TURN.set(context)
        try:
            answer=await answer_agent(student,'안녕',[],{'provider':'lmstudio','model':'fixture','base_url':'http://unused'},'',[],execute,[],lambda:[])
            return context.state,answer
        finally:CURRENT_TURN.reset(token)
    model_server.replies.extend([final('ok'),final('ok')])
    first,_=asyncio.run(run('student-one'));second,_=asyncio.run(run('student-two',first))
    assert first['home_key']==second['home_key']
    roots=list(model_server.root.glob('agent-sessions/*/*/state.json'))
    assert len(roots)==2 and roots[0].parent.parent!=roots[1].parent.parent
    with pytest.raises(HTTPException,match='식별자'):
        asyncio.run(run('student-one',{'engine':'codmes-agent','home_key':'../../foreign'}))


def test_failed_first_turn_keeps_same_conversation_storage_on_retry(monkeypatch,model_server):
    from api.chat_context import CURRENT_TURN,TurnContext
    from adapters.agent_runtime import answer_agent
    async def execute(*args):raise AssertionError('unexpected tool')
    async def run():
        context=TurnContext(conversation_id='session-stable-across-failed-db-answer',request_id='same-request')
        token=CURRENT_TURN.set(context)
        try:
            await answer_agent('student-one','질문',[],{'provider':'lmstudio','model':'fixture','base_url':'http://unused'},'',[],execute,[],lambda:[])
            return context.state
        finally:CURRENT_TURN.reset(token)
    model_server.replies.extend([final(''),final('ok')])
    with pytest.raises(HTTPException,match='empty answer'):asyncio.run(run())
    state=asyncio.run(run())
    roots=list(model_server.root.glob('agent-sessions/*/*/state.json'))
    assert len(roots)==1
    assert roots[0].parent.name==state['home_key']
    saved=json.loads(roots[0].read_text())
    assert sum(m.get('role')=='user' and m.get('content')=='질문' for m in saved['messages'])==1


def test_host_validation_retry_uses_saved_candidate_and_request_identity(monkeypatch,model_server):
    from api.chat_context import CURRENT_TURN,TurnContext
    from adapters.agent_runtime import answer_agent
    validations=[]
    async def execute(*args):raise AssertionError('unexpected tool')
    async def finalize(text,originals):
        validations.append(text)
        if len(validations)==1:raise RuntimeError('host validation unavailable')
        return text+' validated'
    async def run():
        token=CURRENT_TURN.set(TurnContext(conversation_id='validation-retry',request_id='stable-validation-request'))
        try:
            return await answer_agent('student-one','question',[],{'provider':'lmstudio','model':'fixture','base_url':'http://unused'},'',[],execute,[],lambda:[],finalize=finalize)
        finally:CURRENT_TURN.reset(token)
    model_server.replies.append(final('candidate'))
    with pytest.raises(HTTPException,match='host validation unavailable'):asyncio.run(run())
    assert asyncio.run(run())=='candidate validated'
    assert asyncio.run(run())=='candidate validated'
    assert len(model_server.requests)==1
    assert validations==['candidate','candidate']


@pytest.mark.parametrize('effort,configured,expected', [(None,None,None),(None,'high','high'),('none','high','none'),('high',None,'high')])
def test_vllm_worker_preserves_explicit_reasoning_without_ollama_controls(model_server, effort, configured, expected):
    from api.chat_context import CURRENT_TURN, TurnContext
    from adapters.agent_runtime import answer_agent
    async def execute(*args):
        raise AssertionError('unexpected tool')
    async def run():
        token = CURRENT_TURN.set(TurnContext(reasoning_effort=effort))
        try:
            return await answer_agent('student-vllm', 'hello', [], {
                'provider': 'vllm', 'model': 'arbitrary-model', 'base_url': 'http://unused', 'reasoning_effort': configured
            }, '', [], execute, [], lambda: [])
        finally:
            CURRENT_TURN.reset(token)
    model_server.replies.append(final('ok'))
    assert asyncio.run(run()) == 'ok'
    body = model_server.requests[0]['body']
    assert body.get('reasoning_effort') == expected
    assert ('reasoning_effort' in body) == (expected is not None)
    assert 'think' not in body and 'options' not in body


@pytest.mark.parametrize('choice, metadata, expected', [
    ('on', {'allowed_options':['off','medium','xhigh','on'],'default':'xhigh'}, None),
    ('on', {'allowed_options':['off','on'],'default':'off'}, 'medium'),
    ('medium', {'allowed_options':['off','medium','xhigh','on'],'default':'xhigh'}, 'medium'),
])
def test_lmstudio_worker_applies_native_on_without_replacing_named_default(
    model_server, monkeypatch, choice, metadata, expected,
):
    from adapters.agent_runtime import answer_agent
    from api import lmstudio_models
    lookups = []

    async def lookup(client, base, model, *, headers):
        lookups.append(model)
        return metadata

    async def execute(*args):
        raise AssertionError('unexpected tool')

    monkeypatch.setattr(lmstudio_models, 'lmstudio_reasoning_metadata', lookup)
    model_server.replies.append(final('ok'))
    account = {'provider':'lmstudio','model':'arbitrary-model','base_url':'http://unused','reasoning_effort':choice}
    assert asyncio.run(answer_agent('student-lmstudio','hello',[],account,'',[],execute,[],lambda:[])) == 'ok'
    body = model_server.requests[0]['body']
    assert body.get('reasoning_effort') == expected
    assert ('reasoning_effort' in body) == (expected is not None)
    assert lookups == (['arbitrary-model'] if choice == 'on' else [])


@pytest.mark.parametrize('provider, metadata, school, expected', [
    ('ollama', {'values':[False,'low','xhigh'],'default':'xhigh'}, True, 'none'),
    ('ollama', {'values':[False],'default':False}, True, None),
    ('lmstudio', {'allowed_options':['off','medium','xhigh','on'],'default':'xhigh'}, True, 'none'),
    ('lmstudio', {'allowed_options':['off','on'],'default':'on'}, True, 'none'),
    ('lmstudio', {'allowed_options':['on'],'default':'on'}, True, None),
    ('lmstudio', {'allowed_options':['off','on'],'default':'on'}, False, None),
])
def test_school_agent_uses_off_for_an_unset_choice_only_when_supported(
    model_server, monkeypatch, provider, metadata, school, expected,
):
    from adapters.agent_runtime import answer_agent
    from api import chat_context, lmstudio_models

    async def window(client, account):
        if provider == 'ollama':
            account['_knu_ollama_thinking'] = metadata
        return 65536

    async def lookup(*args, **kwargs):
        assert school
        return metadata

    async def execute(*args):
        raise AssertionError('unexpected tool')

    monkeypatch.setattr(chat_context, 'context_window', window)
    monkeypatch.setattr(lmstudio_models, 'lmstudio_reasoning_metadata', lookup)
    model_server.replies.append(final('ok'))
    account = {'provider':provider,'model':'arbitrary-model','base_url':'http://unused','_school_chat':school}
    assert asyncio.run(answer_agent('student','hello',[],account,'',[],execute,[],lambda:[])) == 'ok'
    body = model_server.requests[0]['body']
    assert body.get('reasoning_effort') == expected
    assert ('reasoning_effort' in body) == (expected is not None)


@pytest.mark.parametrize('provider,carrier', [('ollama','reasoning'),('vllm','reasoning_content')])
def test_worker_replays_prior_tool_reasoning_using_provider_carrier(model_server, provider, carrier):
    from adapters.agent_runtime import answer_agent
    first=call('read_record')
    first['choices'][0]['delta']['reasoning']='private continuation fixture'
    model_server.replies.extend([first, final('grounded answer')])
    definitions=[{'name':'read_record','description':'Read a source record.',
                  'parameters':{'type':'object','properties':{}}}]
    async def execute(name, args, fits):
        assert name=='read_record'
        return {'value':{'content':'source evidence'},'images':[]}
    async def run():
        return await answer_agent('student-replay','Read the supplied record.',[],
            {'provider':provider,'model':'arbitrary-model','base_url':'http://unused'},
            '',definitions,execute,['read_record'],lambda:definitions)
    assert asyncio.run(run())=='grounded answer'
    generations=[r for r in model_server.requests if r['path']=='/v1/chat/completions']
    replay=next(message for message in generations[1]['body']['messages']
                if message.get('role')=='assistant' and message.get('tool_calls'))
    assert replay[carrier]=='private continuation fixture'
    assert ('reasoning_content' if carrier=='reasoning' else 'reasoning') not in replay
    assert replay['content']==''
