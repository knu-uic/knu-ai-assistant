"""Remote server policy; no inspection of the harness host's RAM or GPU."""
import json,re
import httpx
from fastapi import HTTPException
import asyncio,os,shutil
from pathlib import Path


def identity(account):
    return {'provider':account['provider'],'endpoint':account.get('base_url')or'https://chatgpt.com/backend-api/codex',
            'model':account['model'],'revision':account.get('_knu_model_revision',''),
            'runtimeConfig':{'profile':account.get('context_profile_revision','')}}


def registry_root():
    from api.runtime_settings import settings_path
    return settings_path().parent/'operational-capacity'


async def operation(account,action,**fields):
    worker=Path(__file__).resolve().parents[1]/'shared/agent_runtime/capacity-worker.mjs'
    node=os.environ.get('KNU_AGENT_NODE')or shutil.which('node')
    if not node:raise HTTPException(503,'대화 실행용 Node.js 런타임이 없습니다.')
    process=await asyncio.create_subprocess_exec(node,str(worker),stdin=asyncio.subprocess.PIPE,
        stdout=asyncio.subprocess.PIPE,stderr=asyncio.subprocess.DEVNULL,
        env={key:os.environ[key]for key in ('PATH','SystemRoot','WINDIR')if key in os.environ})
    payload={'action':action,'root':str(registry_root()),'identity':identity(account),**fields}
    try:
        output,_=await asyncio.wait_for(process.communicate(json.dumps(payload).encode()+b'\n'),15)
        result=json.loads(output)
        if process.returncode or result.get('error'):raise RuntimeError(result.get('error','Capacity adapter failed'))
        return result['value']
    finally:
        if process.returncode is None:process.kill();await process.wait()


async def resolve(account,*,maximum=None,runtime=None,configured=None,private=False):
    value=await operation(account,'resolve',options={'modelMaximum':maximum,'runtimeWindow':runtime,
        'configuredWindow':configured,'defaultWindow':65536 if private else None})
    account['_knu_operational_capacity']=value
    from api.chat_context import CURRENT_TURN
    turn=CURRENT_TURN.get()
    if turn is not None:turn.estimate_scale=value.get('estimateScale',1)
    if value['window']<64000:
        raise HTTPException(503,'현재 제공 서버의 운영 컨텍스트가 에이전트 최소 64,000토큰 기준보다 작습니다. 서버 설정을 확인해주세요. 기록은 보존됩니다.')
    return value['window']


def capacity_reason(error):
    if getattr(error,'capacity_reason',None)in {'memory_exhausted','context_exceeded'}:return error.capacity_reason
    # Inspect error metadata only. Never persist response text or credentials.
    response=getattr(error,'response',None);body='';code=''
    if response is not None:
        try:
            data=response.json();value=data.get('error',data)
            if isinstance(value,dict):code=str(value.get('code',''));body=str(value.get('message',''))
            else:body=str(value)
        except (ValueError,RuntimeError):pass
    text=(body+' '+str(error)).lower()
    if re.search(r'out of memory|insufficient memory|cuda.*outofmemory|kiogpucommandbuffercallbackerroroutofmemory',text)or code=='out_of_memory':return 'memory_exhausted'
    if code in {'context_length_exceeded','context_window_exceeded','input_too_long'}or re.search(r'maximum context length|context (length|window).*(exceed|too (long|large))|input.*exceeds.*context',text):return 'context_exceeded'
    return None


async def record_success(account,usage,raw_estimate=None):
    if not isinstance(usage,dict):return
    tokens=usage.get('input_tokens',usage.get('prompt_tokens'))
    if type(tokens)is int:
        await operation(account,'success',tokens=tokens)
        if type(raw_estimate)is int:
            value=await operation(account,'calibrate',actual=tokens,estimated=raw_estimate)
            account.setdefault('_knu_operational_capacity',{})['estimateScale']=value
            from api.chat_context import CURRENT_TURN
            turn=CURRENT_TURN.get()
            if turn is not None:turn.estimate_scale=value


async def resolve_ollama(client,account,*,configured=None,require_loaded=False):
    from api.chat_context import CURRENT_TURN,MINIMUM_CONTEXT_WINDOW
    explicit=configured is not None
    value=configured
    turn=CURRENT_TURN.get()
    base = account["base_url"].removesuffix("/v1").rstrip("/")
    loaded = 0
    runner = None
    try:
        response = await client.get(base + "/api/ps", timeout=3)
        response.raise_for_status()
        names = {account["model"], account["model"] + ":latest"}
        for model in response.json().get("models", []):
            if model.get("name") in names or model.get("model") in names:
                loaded = int(model.get("context_length") or 0)
                runner = model.get('runner')
                break
    except (httpx.HTTPError, ValueError, TypeError):
        pass
    # /api/ps reports the currently loaded allocation, not a model's hard
    # capability. A previous 32K runner must not silently cap a new 64K task.
    maximum = account.get("_knu_model_context_max", 0)
    if not maximum:
        try:
            response = await client.post(base + "/api/show", json={"model":account["model"]}, timeout=3)
            response.raise_for_status()
            data=response.json()
            account['_knu_ollama_thinking'] = data.get('thinking')
            info = data.get("model_info") or {}
            account['_knu_model_revision']=str(data.get('modified_at')or'')
            architecture = info.get("general.architecture")
            candidates = [v for k,v in info.items() if k.endswith(".context_length") and type(v) is int and v>0]
            maximum = info.get(f"{architecture}.context_length") if architecture else None
            if type(maximum) is not int or maximum<=0:
                maximum = candidates[0] if len(candidates)==1 else 0
            if maximum:account["_knu_model_context_max"] = maximum
        except (httpx.HTTPError, ValueError, TypeError):
            maximum = 0
    if maximum and maximum < MINIMUM_CONTEXT_WINDOW:
        raise HTTPException(503,'선택한 모델은 최소 64,000토큰 컨텍스트 기준을 지원하지 않습니다.')
    # A dynamic MLX maximum is architecture metadata, not proof of RAM
    # capacity. Use a conservative server profile until explicitly set.
    target=await resolve(account,maximum=maximum,runtime=loaded if runner!='mlx' else None,
                         configured=value if explicit else None,private=True)
    if target < MINIMUM_CONTEXT_WINDOW:
        raise HTTPException(503,'서빙 컨텍스트가 최소 64,000토큰 기준보다 작습니다.')
    if maximum:target = min(target, maximum)
    # Every generation sends num_ctx, including cold starts. After a
    # successful call, verify that the server actually honored the request.
    # Ollama 0.40.15 mlxrunner/client.go reports a soft recommendation in
    # /api/ps. Its pipeline.Prepare enforces the model's dynamic maximum,
    # not options.num_ctx. Do not confuse that recommendation with a hard
    # allocation (as used by llama.cpp). Our request budget remains target.
    dynamic = runner == 'mlx' and maximum >= target
    if require_loaded and loaded < target and not dynamic:
        raise HTTPException(503,'서빙 모델의 실제 컨텍스트가 요청한 크기보다 작습니다. 서버 설정을 확인해주세요.')
    account["_knu_native_window_known"] = True
    if turn is not None:
        turn.native_window_known = True
        turn.context_limit = {"source":"ollama_request_policy", "window":target,
            "requested_window":target,"loaded_window":loaded or None,
            "model_maximum":maximum or None,"runner":runner,
            "enforcement":"host_budget_with_dynamic_model_maximum" if dynamic else "native_runner_context",
            "verified":bool(require_loaded and (loaded>=target or dynamic)),
            "operational":account['_knu_operational_capacity']}
        if turn.stats is not None:turn.stats['contextLimit'] = turn.context_limit
    return target


async def resolve_vllm(client, account, *, configured=None):
    from api.serving_endpoint import vllm_base_url
    # The server catalog publishes the effective --max-model-len.
    base = vllm_base_url(account.get('base_url'))
    headers = {'Authorization': f"Bearer {account['api_key']}"} if account.get('api_key') else {}
    try:
        response = await client.get(base + '/models', headers=headers, timeout=5)
        response.raise_for_status()
        payload = response.json()
        if not isinstance(payload, dict) or not isinstance(payload.get('data'), list):
            raise ValueError('Invalid vLLM model catalog')
        entries = [entry for entry in payload['data'] if isinstance(entry, dict)]
        row = next((entry for entry in entries if entry.get('id') == account['model']), None)
        if row is None:
            raise HTTPException(503, '선택한 모델이 현재 vLLM 서버 목록에 없습니다.')
        runtime = row.get('max_model_len')
        if runtime is None and row.get('parent'):
            runtime = next((entry.get('max_model_len') for entry in entries if entry.get('id') == row['parent']), None)
        if type(runtime) is not int or runtime <= 0:
            runtime = None
    except (httpx.HTTPError, KeyError, ValueError, TypeError):
        raise HTTPException(503, 'vLLM 서버의 모델 목록을 확인하지 못했습니다.') from None
    account['_knu_model_revision'] = str(runtime or 'unknown')
    return await resolve(account, runtime=runtime, configured=configured, private=True)
