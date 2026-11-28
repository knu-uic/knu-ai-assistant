import fs from 'node:fs/promises';
import {createReadStream,createWriteStream} from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import {randomUUID} from 'node:crypto';
import * as zlib from 'node:zlib';
import {pipeline} from 'node:stream/promises';

export function installationRoot({platform=process.platform,home=os.homedir(),env=process.env}={}){
  return platform==='win32'?path.join(env.LOCALAPPDATA||path.join(home,'AppData/Local'),'LocalModelRuntimes'):
    platform==='darwin'?path.join(home,'Library/Application Support/LocalModelRuntimes'):path.join(env.XDG_DATA_HOME||path.join(home,'.local/share'),'local-model-runtimes');
}
export function platformPlan(provider,platform=process.platform,arch=process.arch,{release}={}){
  if(!['ollama','lmstudio','vllm'].includes(provider))throw Error('지원하지 않는 로컬 제공자입니다.');
  if(!['darwin','win32','linux'].includes(platform)||!['x64','arm64'].includes(arch))return {provider,available:false,message:'이 OS·CPU의 자동 설치는 지원하지 않습니다. 지원되는 제공자를 선택하세요.'};
  if(provider==='vllm'){
    if(platform==='darwin'&&arch==='arm64'&&(!release||Number(release.split('.')[0])>=24))return {provider,available:true,kind:'vllm-metal',message:'Mac용 vLLM-Metal과 전용 Python 환경을 자동 설치합니다. 설치 후 모델을 선택하세요.'};
    if(platform==='linux')return {provider,available:true,kind:'vllm-cuda',message:'NVIDIA 드라이버를 확인하고 전용 Python 환경에 vLLM을 자동 설치합니다.'};
    return {provider,available:false,message:platform==='win32'?'공식 vLLM은 Windows 네이티브 실행을 지원하지 않습니다. 이 컴퓨터에서는 Ollama 또는 LM Studio를 선택하세요.':'vLLM-Metal 자동 설치에는 Apple Silicon과 macOS 15 이상이 필요합니다.'};
  }
  if(provider==='lmstudio')return platform==='darwin'&&arch!=='arm64'?{provider,available:false,message:'LM Studio의 Mac 지원 대상은 Apple Silicon입니다. Ollama를 선택하세요.'}:
    {provider,available:true,kind:'script',url:`https://lmstudio.ai/install.${platform==='win32'?'ps1':'sh'}`,message:'공식 llmster를 자동 설치하고 모델 서버를 실행합니다.'};
  const asset=platform==='darwin'?'ollama-darwin.tgz':platform==='win32'?`ollama-windows-${arch==='arm64'?'arm64':'amd64'}.zip`:`ollama-linux-${arch==='arm64'?'arm64':'amd64'}.tar.zst`;
  return {provider,available:true,kind:'ollama-archive',asset,message:'공식 Ollama 실행 파일을 다운로드·검증하고 사용자 전용 폴더에 설치합니다.'};
}
function inside(root,file){const rel=path.relative(root,file);return rel&&!rel.startsWith('..')&&!path.isAbsolute(rel);}
export async function managedRuntime(provider,root=installationRoot()){
  try{
    const folder=path.join(root,provider),record=JSON.parse(await fs.readFile(path.join(folder,'current.json'),'utf8'));
    const cli=path.resolve(folder,record.cli);
    if(!inside(folder,cli)||!(await fs.stat(cli)).isFile())return null;
    await fs.access(cli,process.platform==='win32'?0:1);
    return {...record,cli,folder};
  }catch{return null;}
}
export function runtimeEnvironment(provider,cli,root=installationRoot()){
  if(!inside(root,cli))return {};
  return provider==='ollama'?{OLLAMA_MODELS:path.join(root,'models/ollama')}:{HF_HUB_CACHE:path.join(root,'models/huggingface')};
}
async function github(url,{signal,fetchImpl=fetch}={}){
  const response=await fetchImpl('https://api.github.com/'+url,{headers:{'user-agent':'Codmes-KNU-Model-Setup','accept':'application/vnd.github+json'},signal:AbortSignal.any([AbortSignal.timeout(30000),...(signal?[signal]:[])])});
  if(!response.ok)throw Error(`공식 설치 정보 조회 실패 (HTTP ${response.status}). 잠시 후 다시 시도하세요.`);
  return response.json();
}
function assetRecord(repo,release,asset){
  const prefix=`https://github.com/${repo}/releases/download/`;
  let canonical;try{canonical=new URL(asset?.browser_download_url).href;}catch{}
  if(!canonical?.startsWith(prefix)||!/^[\w.+-]+$/.test(asset.name)||!/^sha256:[a-f0-9]{64}$/.test(asset.digest||''))throw Error('공식 릴리스의 파일·SHA256 정보를 확인할 수 없습니다.');
  return {url:asset.browser_download_url,name:asset.name,size:asset.size,sha256:asset.digest.slice(7),version:release.tag_name};
}
export async function releaseAsset(repo,name,options={}){
  const release=await github(`repos/${repo}/releases/latest`,options);
  const asset=release.assets?.find(row=>typeof name==='function'?name(row.name):row.name===name);
  if(!asset)throw Error('현재 OS에 맞는 공식 설치 파일이 없습니다.');
  return assetRecord(repo,release,asset);
}
async function contents(repo,file,ref,options){
  const data=await github(`repos/${repo}/contents/${file}?ref=${encodeURIComponent(ref)}`,options);
  if(data.encoding!=='base64')throw Error('공식 버전 메타데이터 형식이 다릅니다.');
  return Buffer.from(data.content,'base64').toString('utf8');
}
export async function metalAssets(options={}){
  const plugin=await releaseAsset('vllm-project/vllm-metal',name=>/^vllm_metal-.*-cp312-cp312-macosx_.*_arm64\.whl$/.test(name),options);
  let tag;
  try{tag=(await contents('vllm-project/vllm-metal','.github/vllm-release-tag.commit',plugin.version,options)).trim();}
  catch{const legacy=await contents('vllm-project/vllm-metal','install.sh',plugin.version,options);tag='v'+legacy.match(/^VLLM_VERSION="([^"]+)"/m)?.[1];}
  if(!/^v\d+\.\d+\.\d+(?:\.post\d+)?$/.test(tag))throw Error('vLLM-Metal의 호환 코어 버전 정보가 없습니다.');
  const wanted=`vllm-${tag.slice(1)}+cpu-cp38-abi3-macosx_11_0_arm64.whl`;
  // The publisher can upload a final-version wheel under an RC tag. Match
  // the declared wheel version, rather than guessing a tag or installing PyPI.
  const releases=await github('repos/vllm-project/vllm/releases?per_page=30',options);
  for(const release of releases){const asset=release.assets?.find(a=>a.name===wanted);if(asset)return {plugin,core:assetRecord('vllm-project/vllm',release,asset)};}
  throw Error('공식 vLLM-Metal 릴리스에 맞는 Mac 코어 휠을 찾지 못했습니다.');
}
export function safeArchiveList(text){
  const names=text.split(/\r?\n/).filter(Boolean);
  if(!names.length||names.some(name=>{const value=name.replaceAll('\\','/');return value.startsWith('/')||/^[A-Za-z]:/.test(value)||value.split('/').includes('..');}))throw Error('설치 압축 파일의 경로가 올바르지 않습니다.');
  return names;
}
async function unpack(file,directory,{run,signal,progress}={}){
  await fs.mkdir(directory,{recursive:true});
  let archive=file;
  if(file.endsWith('.zst')){
    if(typeof zlib.createZstdDecompress!=='function')throw Error('이 설치에는 Zstandard를 지원하는 Node.js 실행 환경이 필요합니다. 서버매니저 실행 환경을 업데이트하세요.');
    archive=file+'.tar';progress?.({message:'Ollama 설치 파일 압축 해제 중…'});
    await pipeline(createReadStream(file),zlib.createZstdDecompress(),createWriteStream(archive),{signal});
  }
  try{safeArchiveList(await run('tar',['-tf',archive],{signal,timeout:120000}));
    await run('tar',['-xf',archive,'-C',directory],{signal,timeout:600000});
  }finally{if(archive!==file)await fs.rm(archive,{force:true});}
}
async function locate(directory,names){
  for(const name of names){const file=path.join(directory,name);if((await fs.stat(file).catch(()=>null))?.isFile())return file;}
  throw Error('설치 파일에 필요한 실행 프로그램이 없습니다.');
}
async function withInstallLock(folder,run){
  await fs.mkdir(folder,{recursive:true});const file=path.join(folder,'install.lock');
  let lock;
  try{lock=await fs.open(file,'wx');}
  catch(error){
    if(error.code!=='EEXIST')throw error;
    let alive=true;
    try{const info=JSON.parse(await fs.readFile(file,'utf8'));try{process.kill(info.pid,0);}catch(e){if(e.code==='ESRCH')alive=false;}}
    catch{alive=Date.now()-(await fs.stat(file)).mtimeMs<300000;}
    if(alive)throw Error('다른 서버매니저가 이 프로그램을 설치 중입니다. 완료 후 다시 확인하세요.');
    await fs.rm(file,{force:true});lock=await fs.open(file,'wx');
  }
  try{await lock.writeFile(JSON.stringify({pid:process.pid}));return await run();}
  finally{await lock.close();await fs.rm(file,{force:true});}
}
async function getAsset(asset,folder,options){
  const free=await fs.statfs(folder).catch(()=>null);
  if(free&&asset.size&&Number(free.bavail)*Number(free.bsize)<asset.size*4)throw Error('프로그램 다운로드·압축 해제를 위한 디스크 공간이 부족합니다.');
  const file=path.join(folder,asset.name);
  await options.download(asset.url,file,{...options,sha256:asset.sha256,limit:16*1024**3});
  return file;
}
async function ensureUv(root,options){
  const existing=await managedRuntime('uv',root);if(existing)return existing.cli;
  const platform=options.platform||process.platform,arch=options.arch||process.arch;
  const target=`${arch==='arm64'?'aarch64':'x86_64'}-${platform==='darwin'?'apple-darwin':'unknown-linux-gnu'}`;
  const folder=path.join(root,'uv'),job=path.join(folder,'instances',randomUUID());await fs.mkdir(job,{recursive:true});
  try{
    const asset=await releaseAsset('astral-sh/uv',`uv-${target}.tar.gz`,options);
    const archive=await getAsset(asset,job,options);await unpack(archive,job,options);
    const cli=await locate(job,[`uv-${target}/uv`,'uv']);
    await options.run(cli,['--version'],options);await fs.rm(archive,{force:true});
    await fs.writeFile(path.join(folder,'current.json'),JSON.stringify({cli:path.relative(folder,cli),version:asset.version}));
    return cli;
  }catch(error){await fs.rm(job,{recursive:true,force:true});throw error;}
}
export async function installManaged(provider,options){
  const platform=options.platform||process.platform;
  const root=options.managedRoot||installationRoot(),plan=platformPlan(provider,platform,options.arch,{release:options.release||os.release()});
  if(!plan.available)throw Error(plan.message);
  const folder=path.join(root,provider);
  return withInstallLock(folder,async()=>{
    const ready=await managedRuntime(provider,root);if(ready)return ready;
    const job=path.join(folder,'instances',randomUUID());await fs.mkdir(job,{recursive:true});
    const {run,signal,progress=()=>{}}=options;let record;
    try{
      if(provider==='ollama'){
        if(plan.asset.endsWith('.zst')&&typeof zlib.createZstdDecompress!=='function')throw Error('이 설치에는 Zstandard를 지원하는 Node.js 실행 환경이 필요합니다. 서버매니저 실행 환경을 업데이트하세요.');
        progress({message:'공식 Ollama 릴리스 확인 중…'});
        const asset=await releaseAsset('ollama/ollama',plan.asset,options);
        const archive=await getAsset(asset,job,options);progress({message:'Ollama 설치 중…'});await unpack(archive,job,options);
        const cli=await locate(job,platform==='win32'?['ollama.exe','bin/ollama.exe']:['ollama','bin/ollama']);
        await run(cli,['--version'],{signal,timeout:30000});await fs.rm(archive,{force:true});
        record={cli:path.relative(folder,cli),version:asset.version,backend:'ollama',asset};
      }else if(provider==='vllm'){
        if(plan.kind==='vllm-cuda'){
          try{await run('nvidia-smi',['--query-gpu=driver_version','--format=csv,noheader'],{signal,timeout:10000});}
          catch{throw Error('vLLM 자동 설치에는 사용 가능한 NVIDIA 드라이버가 필요합니다. 이 환경에서는 Ollama 또는 LM Studio를 선택하세요.');}
        }
        progress({message:'vLLM 전용 Python 환경 준비 중…'});
        const uv=await ensureUv(root,options),env={...process.env,UV_PYTHON_INSTALL_DIR:path.join(root,'python'),UV_CACHE_DIR:path.join(root,'cache/uv')};
        await run(uv,['--no-config','venv','--python','3.12','--managed-python',path.join(job,'env')],{signal,progress,timeout:900000,env});
        const python=path.join(job,'env/bin/python'),installArgs=['--no-config','pip','install','--python',python];
        if(plan.kind==='vllm-metal'){
          const assets=await metalAssets(options);
          progress({message:'호환 버전의 vLLM 코어 다운로드 중…'});
          const core=await getAsset(assets.core,job,options),plugin=await getAsset(assets.plugin,job,options);
          await run(uv,[...installArgs,core,plugin],{signal,progress,timeout:3600000,env});
          const pins=(await run(python,['-I','-c','from importlib.metadata import distribution; print(distribution("vllm-metal").locate_file("vllm_metal/requirements-torch.txt"))'],{signal})).trim();
          if((await fs.stat(pins).catch(()=>null))?.isFile())await run(uv,[...installArgs,'-r',pins],{signal,progress,timeout:1800000,env});
          record={version:assets.plugin.version,backend:'metal',assets};await fs.rm(core,{force:true});await fs.rm(plugin,{force:true});
        }else{
          await run(uv,[...installArgs,'--torch-backend=auto','vllm'],{signal,progress,timeout:3600000,env});record={backend:'cuda'};
        }
        const cli=path.join(job,'env/bin/vllm');
        const version=await run(cli,['--version'],{signal,progress,timeout:120000});
        progress({message:'vLLM 추론 백엔드 확인 중…'});
        const check=plan.kind==='vllm-metal'?
          'import json; import mlx.core as mx; from vllm.platforms import current_platform; assert type(current_platform).__module__.startswith("vllm_metal"), "Metal plugin not active"; print(json.dumps({"platform":type(current_platform).__name__,"device":str(mx.default_device())}))':
          'import json,torch; assert torch.cuda.is_available(), "CUDA is not available"; print(json.dumps({"cuda":torch.version.cuda,"available":True}))';
        const checked=await run(python,['-I','-c',check],{signal,progress,timeout:120000});
        const validation=JSON.parse(checked.trim().split(/\r?\n/).findLast(line=>line.startsWith('{'))||'null');
        if(!validation)throw Error('설치한 vLLM 백엔드를 확인하지 못했습니다.');
        record={...record,cli:path.relative(folder,cli),version:record.version||version.trim(),python:path.relative(folder,python),validation};
      }else throw Error('이 프로그램은 공식 설치 스크립트로 설치합니다.');
      signal?.throwIfAborted();
      const temporary=path.join(folder,`current-${randomUUID()}.json`);
      await fs.writeFile(temporary,JSON.stringify({...record,installedAt:new Date().toISOString()},null,2)+'\n');await fs.rename(temporary,path.join(folder,'current.json'));
      progress({message:'프로그램 설치와 실행 파일 검증을 완료했습니다.'});return managedRuntime(provider,root);
    }catch(error){await fs.rm(job,{recursive:true,force:true});throw error;}
  });
}
