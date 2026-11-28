"""KNU permission/storage binding to the shared independently authored engine."""
import asyncio
import hashlib
import json
import os
import shutil
import re
from pathlib import Path
from uuid import uuid4

import httpx
from fastapi import HTTPException
from api.runtime_settings import settings_path

WORKER=Path(__file__).resolve().parents[1]/'shared/agent_runtime/worker.mjs'


def conversation_session_key(student_id, conversation_id):
    return hashlib.sha256(f"{student_id}:{conversation_id}".encode()).hexdigest()[:32]


def session_root(student_id, key, *, source_review=False):
    return settings_path().parent / ("source-reviews" if source_review else "agent-sessions") / (
        hashlib.sha256(student_id.encode()).hexdigest()) / key


async def answer_agent(student_id,question,history,account,instructions,definitions,execute,read_only,catalog,finalize=None,source_review=None):
    from api.chat_context import CURRENT_TURN,context_window,credentials
    from api.generation_options import generation_options, reasoning_off_choice
    from api.lmstudio_models import lmstudio_on_alias, lmstudio_reasoning_metadata
    context=CURRENT_TURN.get()
    previous=context.state if context and isinstance(context.state,dict) and context.state.get('engine')=='codmes-agent' else {}
    key=previous.get('home_key') or (
        conversation_session_key(student_id, context.conversation_id)
        if context and context.conversation_id else uuid4().hex)
    if not re.fullmatch(r'[a-f0-9]{32}',key):
        raise HTTPException(409,'대화 실행 상태의 저장소 식별자가 올바르지 않습니다.')
    root=session_root(student_id, key, source_review=bool(source_review))
    base,headers=credentials(account)
    requested_effort=getattr(context,'reasoning_effort',None)
    effort=requested_effort if requested_effort is not None else account.get('reasoning_effort')
    school_default=effort is None and account.get('_school_chat',False)
    async with httpx.AsyncClient(timeout=15) as client:
        window=await context_window(client,account)
        if account['provider']=='ollama' and school_default:
            metadata=account.get('_knu_ollama_thinking')
            allowed=metadata.get('values') if isinstance(metadata,dict) else None
            if isinstance(allowed,list) and allowed!=[False]:
                effort=reasoning_off_choice(allowed)
        if account['provider']=='lmstudio' and (effort=='on' or school_default):
            try:
                metadata=await lmstudio_reasoning_metadata(client,base,account['model'],headers=headers)
            except (httpx.HTTPError, ValueError, TypeError, AttributeError):
                metadata=None
            allowed=metadata.get('allowed_options') if metadata else None
            if isinstance(allowed,list):
                if school_default and allowed!=['off']:
                    effort=reasoning_off_choice(allowed)
                elif effort=='on' and lmstudio_on_alias(allowed,metadata.get('default')) is not None:
                    # Chat Completions rejects "on"; omitting it uses the same default tier.
                    effort=None
    node=os.environ.get('KNU_AGENT_NODE') or shutil.which('node')
    if not node:
        raise HTTPException(503,'대화 실행용 Node.js 런타임이 없습니다.')
    environment={key:os.environ[key] for key in ('PATH','SystemRoot','WINDIR','NODE_EXTRA_CA_CERTS','SSL_CERT_FILE') if key in os.environ}
    process=await asyncio.create_subprocess_exec(node,str(WORKER),
        stdin=asyncio.subprocess.PIPE,stdout=asyncio.subprocess.PIPE,stderr=asyncio.subprocess.DEVNULL,
        limit=128*1024*1024,env=environment)
    responses=account['provider']in {'openai','openai-codex'}
    options=generation_options(account['provider'],account['model'],responses=responses,reasoning_effort=effort)
    if account['provider']=='ollama':options.update(options={'num_ctx':window})
    provider={'baseUrl':base,'model':account['model'],'headers':headers,'contextWindow':window,
              'tokenization':account['provider'] if account['provider']in {'vllm','lmstudio','openai','google'} else None,
              'tokenizationApiToken':account.get('api_key') or '',
              'reasoningSummaries':bool(context and context.on_event),
              'reasoningField':'reasoning' if account['provider']=='ollama' else 'reasoning_content',
              'mode':'codex_responses' if account['provider']=='openai-codex' else 'responses' if responses else 'chat_completions','options':options}
    stats={'engine':'codmes-agent','contextWindow':window}
    async def publish_context(limit, tokens=None, estimated=False):
        if context:
            context.context_usage = {'provider':account['provider'], 'model':account['model'],
                                     'window':limit, 'input_tokens':tokens, 'estimated':estimated}
            await context.emit({'type':'context.usage','usage':context.context_usage})

    from api.operational_capacity import identity,registry_root,record_success
    fits_pending={}
    handlers=set()
    async def send(value):
        process.stdin.write((json.dumps(value,ensure_ascii=False,default=str)+'\n').encode())
        await process.stdin.drain()
    async def fits(value):
        request_id=uuid4().hex
        future=asyncio.get_running_loop().create_future()
        fits_pending[request_id]=future
        try:
            await send({'type':'fit_request','id':request_id,'value':value})
            return await future
        finally:
            fits_pending.pop(request_id,None)
    async def tool(frame):
        try:
            result=await execute(frame['call']['name'],frame['call']['arguments'],fits)
            await send({'type':'tool_result','id':frame['id'],'result':result})
        except Exception as error:
            await send({'type':'tool_result','id':frame['id'],'error':{'message':str(error)}})
    try:
        await send({'type':'run','root':str(root),'provider':provider,'instructions':instructions,
            'requestId':context.request_id if context else None,'finalize':finalize is not None,
            'estimateScale':account.get('_knu_operational_capacity',{}).get('estimateScale',1.25),
            'operational':{'root':str(registry_root()),'identity':identity(account)},
            'tools':[{'type':'function','function':{'name':d['name'],'description':d.get('description',''),
                       'parameters':d.get('parameters',d.get('inputSchema'))}}for d in definitions],
            'readOnlyTools':read_only,'question':question,
            'history':[{'role':m.role,'content':m.content}for m in history],
            # Opt-in only. The caller supplies already-authorized text snapshots,
            # never client filesystem paths or credentials to a child agent.
            **({'sourceReview':source_review} if source_review else {})})
        if context:
            context.state={'engine':'codmes-agent','home_key':key}
            context.stats=stats
        await publish_context(window)
        while line:=await process.stdout.readline():
            frame=json.loads(line)
            if frame['type']=='event':
                event=frame['event']
                if event['type']=='context.occupancy':
                    await publish_context(event['window'], event['inputTokens'], event['estimated'])
                    continue
                if event['type']=='context.compacted':stats['compactions']=event['count']
                if event['type']=='context.pruned':stats['prunings']=event['count']
                if event['type']=='generation.output_recovery':stats['outputRecovery']=event['mode']
                if event['type']=='usage.reported':await record_success(account,event.get('usage'),event.get('rawEstimate'))
                stats['status']=event.get('status',stats.get('status'))
                if context:
                    await context.emit(event)
            elif frame['type']=='tool':
                task=asyncio.create_task(tool(frame));handlers.add(task);task.add_done_callback(handlers.discard)
            elif frame['type']=='catalog':
                definitions=catalog()
                await send({'type':'catalog_result','id':frame['id'],'result':[
                    {'type':'function','function':{'name':d['name'],'description':d.get('description',''),'parameters':d['parameters']}}
                    for d in definitions]})
            elif frame['type']=='finalize':
                try:
                    originals=[]
                    for ref in frame.get('sourceRefs',[]):
                        if not re.fullmatch(r'[a-f0-9]{64}',ref):
                            raise RuntimeError('Invalid original source reference')
                        raw=await asyncio.to_thread((root/'originals'/f'{ref}.json').read_bytes)
                        if hashlib.sha256(raw).hexdigest()!=ref:
                            raise RuntimeError('Archived source hash mismatch')
                        originals.append(json.loads(raw))
                    value=await finalize(frame['text'],originals)
                    await send({'type':'finalize_result','id':frame['id'],'result':value})
                except Exception as error:
                    await send({'type':'finalize_result','id':frame['id'],'error':{'message':str(error),'status':getattr(error,'status_code',502)}})
            elif frame['type']=='fit_result':
                future=fits_pending.get(frame['id'])
                if future and not future.done():
                    if frame.get('error'):future.set_exception(RuntimeError(frame['error']))
                    else:future.set_result(frame['fits'])
            elif frame['type']=='result':
                stats.update(frame['context'])
                if context:
                    if frame.get('timeline'):
                        # The worker's accepted items also cover a retried host commit.
                        from api.chat_activity import TurnTimeline
                        timeline = TurnTimeline()
                        for event in frame['timeline']:
                            timeline.observe(event)
                        context.timeline = timeline
                    context.final_item_id = frame.get('finalId')
                    context.tool_activity=context.timeline.completed(frame.get('toolActivity', []))
                return frame['reply']
            elif frame['type']=='error':
                # Preserve the worker's failure category for session diagnostics.
                # A serving/protocol failure is not evidence of a harness defect
                # or a model's factual accuracy. Keep the HTTP message contract.
                stats['failure']={key:frame['error'][key] for key in
                    ('code','origin','finishReason','capacityError','outputLimit') if key in frame['error']}
                raise HTTPException(frame['error'].get('status')or 502,frame['error']['message'])
        raise HTTPException(502,'대화 실행기가 답변 완료 전에 종료되었습니다.')
    finally:
        pending_handlers=list(handlers)
        for handler in pending_handlers:handler.cancel()
        if pending_handlers:await asyncio.gather(*pending_handlers,return_exceptions=True)
        for future in fits_pending.values():
            if not future.done():future.cancel()
        process.stdin.close()
        try:
            await asyncio.wait_for(process.wait(),5)
        except asyncio.TimeoutError:
            process.terminate()
            await process.wait()
