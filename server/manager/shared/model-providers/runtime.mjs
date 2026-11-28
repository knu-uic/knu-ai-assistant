// Local, operator-invoked setup. Inference and persistent model settings remain
// owned by the existing application/provider adapters.
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {spawn} from 'node:child_process';
import {createInterface} from 'node:readline';
import {fileURLToPath} from 'node:url';
import {createHash} from 'node:crypto';
import {platformPlan,installationRoot,managedRuntime,runtimeEnvironment,installManaged} from './installation.mjs';
export {platformPlan} from './installation.mjs';

export const defaults={ollama:'http://127.0.0.1:11434/v1',lmstudio:'http://127.0.0.1:1234/v1',vllm:'http://127.0.0.1:8000/v1'};

export function localBase(provider,value){
  if(!Object.hasOwn(defaults,provider))throw Error('지원하지 않는 제공자입니다.');
  const u=new URL(value||defaults[provider]);
  if(u.protocol!=='http:'||!['localhost','127.0.0.1','[::1]'].includes(u.hostname)||u.username||u.password||u.search||u.hash||!['','/','/v1','/v1/'].includes(u.pathname))
    throw Error('프로그램 관리는 이 컴퓨터의 HTTP 모델 서버 주소를 사용합니다.');
  return u.origin;
}
export function modelName(value){
  if(typeof value!=='string'||!value.trim()||value.length>255||value.startsWith('-')||/[\x00-\x20\x7f]/.test(value))throw Error('정확한 모델 이름 또는 저장소 식별자를 입력하세요.');
  return value.trim();
}
export async function findCli(provider,{platform=process.platform,home=os.homedir(),env=process.env,access=fs.access,managedRoot=installationRoot()}={}){
  const managed=await managedRuntime(provider,managedRoot);if(managed)return managed.cli;
  const exe=provider==='ollama'?'ollama':provider==='vllm'?'vllm':'lms',name=exe+(platform==='win32'?'.exe':'');
  const candidates=[...String(env.PATH||'').split(platform==='win32'?';':':').filter(Boolean).map(dir=>path.join(dir,name))];
  if(provider==='lmstudio'){
    let root=path.join(home,'.lmstudio');
    try{const pointer=(await fs.readFile(path.join(home,'.lmstudio-home-pointer'),'utf8')).trim();if(path.isAbsolute(pointer))root=pointer;}catch{}
    candidates.push(path.join(root,'bin',name),path.join(home,'.cache/lm-studio/bin',name));
  }else if(provider==='vllm'){
    if(platform!=='win32')candidates.push(path.join(home,'.venv-vllm-metal/bin/vllm'));
  }else{
    if(platform==='darwin')candidates.push('/Applications/Ollama.app/Contents/Resources/ollama',path.join(home,'Applications/Ollama.app/Contents/Resources/ollama'),'/usr/local/bin/ollama');
    if(platform==='win32')candidates.push(path.join(env.LOCALAPPDATA||path.join(home,'AppData/Local'),'Programs/Ollama',name));
    if(platform==='linux')candidates.push('/usr/local/bin/ollama','/usr/bin/ollama');
  }
  for(const file of candidates){try{await access(file,platform==='win32'?0:1);return file;}catch{}}
  return null;
}
export async function cli(file,args,{signal,progress,timeout=120000,env=process.env}={}){
  signal?.throwIfAborted();
  return new Promise((resolve,reject)=>{
    const child=spawn(file,args,{stdio:['ignore','pipe','pipe'],windowsHide:true,env,signal});
    let out='',tail='';
    const timer=setTimeout(()=>{child.kill();reject(Error('실행 시간이 초과되었습니다. 다시 시도하세요.'));},timeout);
    child.stdout.on('data',chunk=>{out=(out+chunk).slice(-4*1024*1024);progress?.({message:clean(chunk.toString())});});
    child.stderr.on('data',chunk=>{tail=(tail+chunk).slice(-2000);progress?.({message:clean(chunk.toString())});});
    child.on('error',error=>{clearTimeout(timer);reject(error);});
    child.on('close',code=>{clearTimeout(timer);code===0?resolve(out):reject(Error(signal?.aborted?'작업을 취소했습니다.':clean(tail)||`프로그램이 종료되었습니다 (${code}).`));});
  });
}
const clean=text=>String(text).replace(/\x1b\[[0-?]*[ -/]*[@-~]/g,'').replace(/[\x00-\x08\x0b-\x1f\x7f]/g,'').slice(-500);
const headers=req=>({'content-type':'application/json',...(req.apiKey?{authorization:`Bearer ${req.apiKey}`}:{})});
async function json(url,init={},fetchImpl=fetch){
  const response=await fetchImpl(url,{...init,signal:AbortSignal.any([AbortSignal.timeout(120000),...(init.signal?[init.signal]:[])])});
  if(!response.ok)throw Error(`모델 서버가 HTTP ${response.status}을 반환했습니다. 주소·인증·실행 상태를 확인하세요.`);
  return response.json();
}
export async function inspect(req,{fetchImpl=fetch,find,platform=process.platform,arch=process.arch,managedRoot=installationRoot()}={}){
  const locate=find||(provider=>findCli(provider,{managedRoot}));
  const base=localBase(req.provider,req.baseUrl),cliPath=await locate(req.provider);
  let models=[],error=null;
  try{
    const data=await json(base+(req.provider==='ollama'?'/api/tags':'/v1/models'),{headers:headers(req),signal:AbortSignal.any([AbortSignal.timeout(2500),...(req.signal?[req.signal]:[])])},fetchImpl);
    models=(data.models||data.data||[]).map(row=>({id:row.name||row.id,type:row.type||null})).filter(row=>typeof row.id==='string');
  }catch(e){if(req.signal?.aborted)throw e;error=e.message;}
  if(req.provider==='vllm'&&error)try{models=JSON.parse(await fs.readFile(path.join(managedRoot,'vllm/models.json'),'utf8'));}catch{}
  return {platform,arch,provider:req.provider,baseUrl:base+'/v1',installed:!!cliPath,cliPath,running:error===null,models,error,installation:platformPlan(req.provider,platform,arch,{release:os.release()})};
}
export async function verify(req,{fetchImpl=fetch}={}){
  const base=localBase(req.provider,req.baseUrl),results={};
  const request=async(route,body)=>json(base+'/v1/'+route,{method:'POST',headers:headers(req),body:JSON.stringify(body),signal:req.signal},fetchImpl);
  // Verify the endpoint that the application actually uses, including Ollama's
  // native embedding path in KNU and its OpenAI-compatible path in Codmes.
  for(const [role,model]of Object.entries(req.roles||{})){
    modelName(model);
    req.progress?.({message:`${role==='embedding'?'임베딩':role==='refine'?'공지 정제':'채팅'} 모델 검사 중…`});
    if(role==='embedding'){
      const native=req.provider==='ollama'&&req.embeddingProtocol==='ollama';
      const data=native?await json(base+'/api/embed',{method:'POST',headers:headers(req),body:JSON.stringify({model,input:['연결 확인'],truncate:false}),signal:req.signal},fetchImpl)
        :await request('embeddings',{model,input:['연결 확인']});
      const vector=native?data.embeddings?.[0]:data.data?.[0]?.embedding;
      if(!Array.isArray(vector)||!vector.length||vector.some(n=>typeof n!=='number'||!Number.isFinite(n)))throw Error('유효한 임베딩 벡터가 반환되지 않았습니다.');
      if(req.requiredDimension&&vector.length!==req.requiredDimension)throw Error(`이 저장소는 ${req.requiredDimension}차원이 필요합니다. 선택한 모델은 ${vector.length}차원입니다.`);
      results[role]={ok:true,dimension:vector.length};
    }else{
      const data=await request('chat/completions',{model,messages:[{role:'user',content:'Reply OK.'}],max_tokens:8,stream:false});
      if(!data.choices?.[0]?.message)throw Error('유효한 채팅 응답이 반환되지 않았습니다.');
      results[role]={ok:true};
    }
  }
  if(!Object.keys(results).length)throw Error('설정할 작업을 하나 이상 선택하세요.');
  return results;
}
export async function download(url,file,{signal,progress,limit=1024*1024*1024,sha256,fetchImpl=fetch}={}){
  signal?.throwIfAborted();
  const hash=createHash('sha256');
  const response=await fetchImpl(url,{signal:AbortSignal.any([AbortSignal.timeout(1800000),...(signal?[signal]:[])])});
  if(!response.ok||!response.body)throw Error(`공식 설치 파일을 받을 수 없습니다 (HTTP ${response.status}).`);
  const handle=await fs.open(file+'.part','w');let bytes=0,last=0;
  try{
    for await(const chunk of response.body){signal?.throwIfAborted();bytes+=chunk.length;if(bytes>limit)throw Error('설치 파일 크기가 예상 범위를 초과했습니다.');hash.update(chunk);await handle.write(chunk);
      if(Date.now()-last>250){last=Date.now();progress?.({message:'공식 설치 파일 다운로드 중…',bytes,total:Number(response.headers.get('content-length'))||null});}}
    signal?.throwIfAborted();if(sha256&&hash.digest('hex')!==sha256)throw Error('공식 설치 파일의 SHA256 검증에 실패했습니다.');
    await handle.close();await fs.rename(file+'.part',file);
  }catch(error){await handle.close().catch(()=>{});await fs.rm(file+'.part',{force:true});throw error;}
}
export async function execute(req,options={}){
  const {signal,progress=()=>{},root}=options;req={...req,signal,progress};
  const managedRoot=options.managedRoot||installationRoot();
  const find=options.find||(provider=>findCli(provider,{managedRoot}));
  options={...options,find,managedRoot};
  if(req.action==='inspect_all')return Promise.all(['ollama','lmstudio','vllm'].map(provider=>inspect({...req,...req.connections?.[provider],provider},options)));
  const base=localBase(req.provider,req.baseUrl);
  if(req.action==='inspect')return inspect(req,options);
  if(req.action==='verify')return verify(req,options);
  if(req.action==='install'){
    const existing=await find(req.provider);
    if(!existing){
      const plan=platformPlan(req.provider);if(!plan.available)throw Error(plan.message);
      await fs.mkdir(root,{recursive:true});
      if(req.provider==='lmstudio'){
        const file=path.join(root,`installer-lmstudio.${process.platform==='win32'?'ps1':'sh'}`);
        await download(plan.url,file,{signal,progress,limit:2*1024*1024});
        progress({message:'공식 llmster 자동 설치 중…'});
        await cli(process.platform==='win32'?'powershell.exe':'/bin/sh',process.platform==='win32'?['-NoProfile','-ExecutionPolicy','Bypass','-File',file]:[file],{signal,progress,timeout:1800000,env:{...process.env,LMS_NO_MODIFY_PATH:'1'}});
        if(!await find(req.provider))throw Error('설치 실행 후 LM Studio 실행 파일을 찾지 못했습니다. 설치 로그를 확인하세요.');
      }else await installManaged(req.provider,{...options,run:cli,download,signal,progress});
    }
    if(req.provider==='vllm')return {message:'vLLM 설치를 확인했습니다. 모델을 다운로드하면 서버를 자동 실행합니다.'};
    await execute({...req,action:'start'},options);
    return {message:'프로그램 설치와 모델 서버 실행을 확인했습니다. 사용할 모델을 다운로드하거나 작업별 설정에서 선택하세요.'};
  }
  const executable=await find(req.provider);
  if(!executable)throw Error('먼저 프로그램 자동 설치를 완료하세요.');
  if(req.action==='start'){
    const current=await inspect(req,options);
    if(current.running){
      if(req.provider==='vllm'&&req.model&&!current.models.some(row=>row.id===req.model))throw Error('이 포트에서는 다른 vLLM 모델이 실행 중입니다. 기존 서버를 종료한 뒤 다시 실행하세요.');
      return {message:'이미 실행 중입니다.'};
    }
    await fs.mkdir(root,{recursive:true});let child;
    progress({message:'모델 서버 실행 중…'});
    const host=new URL(base).hostname.replace(/^\[|\]$/g,'');
    if(req.provider==='lmstudio')await cli(executable,['server','start','--bind',host,'--port',new URL(base).port||'80'],{signal,progress});
    else{
      const model=req.provider==='vllm'?modelName(req.model):null;
      const args=req.provider==='vllm'?['serve',model,'--host',host,'--port',new URL(base).port||'80']:['serve'];
      const log=await fs.open(path.join(root,req.provider+'.log'),'a');
      try{child=spawn(executable,args,{detached:true,stdio:['ignore',log.fd,log.fd],windowsHide:true,
          env:{...process.env,...runtimeEnvironment(req.provider,executable,managedRoot),...(req.provider==='ollama'?{OLLAMA_HOST:base}:{})}});
        await new Promise((resolve,reject)=>{child.once('spawn',resolve);child.once('error',reject);});child.unref();}finally{await log.close();}
    }
    try{
      for(let i=0;i<(req.provider==='vllm'?600:30);i++){
        signal?.throwIfAborted();
        if(child&&(child.exitCode!==null||child.signalCode!==null))throw Error('모델 서버 프로세스가 종료되었습니다.');
        const state=await inspect(req,options);if(state.running)return {...state,...(child?{startedPid:child.pid}:{})};
        if(i%10===0)progress({message:req.provider==='vllm'?'vLLM이 모델을 불러오는 중…':'모델 서버 준비 중…'});
        await new Promise(resolve=>setTimeout(resolve,500));
      }
      throw Error('모델 서버 시작 시간이 초과되었습니다.');
    }catch(error){
      if(child&&child.exitCode===null){try{process.platform==='win32'?child.kill():process.kill(-child.pid,'SIGTERM');}catch{}}
      let tail='';try{tail=clean((await fs.readFile(path.join(root,req.provider+'.log'),'utf8')).slice(-1500));}catch{}
      throw Error(signal?.aborted?'작업을 취소했습니다.':`${error.message} ${tail}`);
    }
  }
  if(req.action==='pull'){
    const model=modelName(req.model);
    if(req.provider==='vllm'){
      if(!/^[A-Za-z0-9][A-Za-z0-9._-]*\/[A-Za-z0-9][A-Za-z0-9._-]*$/.test(model))throw Error('Hugging Face의 조직/모델 형식으로 입력하세요.');
      const resolved=await fs.realpath(executable),python=path.join(path.dirname(resolved),'python');
      progress({message:'vLLM 모델 다운로드 중…'});
      const env={...process.env,...runtimeEnvironment('vllm',executable,managedRoot)};
      await cli(python,['-c','from huggingface_hub import snapshot_download; import sys; snapshot_download(sys.argv[1])',model],{signal,progress,env,timeout:7200000});
      const file=path.join(managedRoot,'vllm/models.json');await fs.mkdir(path.dirname(file),{recursive:true});
      let models=[];try{models=JSON.parse(await fs.readFile(file,'utf8'));}catch{}
      if(!models.some(row=>row.id===model))models.push({id:model,type:null});await fs.writeFile(file,JSON.stringify(models));
      await execute({...req,action:'start',model},options);
    }else if(req.provider==='lmstudio')await cli(executable,['get',model,'--yes'],{signal,progress,timeout:7200000});
    else{
      const response=await fetch(base+'/api/pull',{method:'POST',headers:headers(req),body:JSON.stringify({model,stream:true}),signal:AbortSignal.any([AbortSignal.timeout(7200000),...(signal?[signal]:[])])});
      if(!response.ok||!response.body)throw Error(`모델 다운로드 요청 실패 (HTTP ${response.status}).`);
      let pending='',finished=false;const decoder=new TextDecoder();
      const consume=line=>{if(!line.trim())return;const frame=JSON.parse(line);if(frame.error)throw Error(frame.error);if(frame.status==='success')finished=true;progress({message:frame.status,bytes:frame.completed,total:frame.total});};
      for await(const chunk of response.body){pending+=decoder.decode(chunk,{stream:true});let end;
        while((end=pending.indexOf('\n'))>=0){consume(pending.slice(0,end));pending=pending.slice(end+1);}}
      pending+=decoder.decode();consume(pending);
      if(!finished)throw Error('모델 다운로드가 완료되기 전에 연결이 종료되었습니다. 다시 다운로드하면 이어받기를 시도합니다.');
    }
    return {message:'모델 다운로드를 완료했습니다.'};
  }
  throw Error('지원하지 않는 모델 프로그램 작업입니다.');
}

if(process.argv[1]&&await fs.realpath(process.argv[1]).catch(()=>null)===fileURLToPath(import.meta.url)){
  const abort=new AbortController();let running=false,done=false;
  const lines=createInterface({input:process.stdin});
  lines.once('close',()=>{if(!done)abort.abort();});
  lines.on('line',line=>{
    let value;
    try{value=JSON.parse(line);}catch{return;}
    if(value?.cancel){abort.abort();return;}
    if(running)return;running=true;
    void(async()=>{
      try{
        const root=process.env.MODEL_PROVIDERS_ROOT;if(!root||!path.isAbsolute(root))throw Error('모델 프로그램 저장소가 없습니다.');
        await fs.mkdir(root,{recursive:true});
        const result=await execute(value,{root,signal:abort.signal,progress:value=>process.stdout.write(JSON.stringify({progress:value})+'\n')});
        process.stdout.write(JSON.stringify({result})+'\n');
      }catch(error){process.stdout.write(JSON.stringify({error:abort.signal.aborted?'작업을 취소했습니다.':error.message})+'\n');}
      finally{done=true;lines.close();process.stdin.destroy();}
    })();
  });
}
