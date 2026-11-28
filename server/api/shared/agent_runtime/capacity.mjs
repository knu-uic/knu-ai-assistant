// Server-scoped operational policy. Never inspect the harness machine's RAM.
import {createHash,randomUUID} from 'node:crypto';
import fs from 'node:fs/promises';
import path from 'node:path';
export const CAPACITY_FAILURE_TTL_MS=30*60*1000;
const valid=n=>Number.isInteger(n)&&n>=512&&n<=2000000;
export function capacityIdentity({provider,endpoint,model,revision='',runtimeConfig={}}){
 const url=new URL(endpoint);url.username='';url.password='';url.search='';url.hash='';
 url.pathname=url.pathname.replace(/\/(v1|api)\/?$/,'').replace(/\/$/,'');
 const config=Object.fromEntries(Object.entries(runtimeConfig).sort(([a],[b])=>a.localeCompare(b)));
 return createHash('sha256').update(JSON.stringify([provider,url.toString(),model,revision,config])).digest('hex');
}
export function classifyCapacityError(error){
 const text=String(error?.body || error?.message || '').toLowerCase();
 const code=String(error?.code || '').toLowerCase();
 if(/out of memory|insufficient memory|cuda.*outofmemory|kiogpucommandbuffercallbackerroroutofmemory/.test(text)||code==='out_of_memory')return 'memory_exhausted';
 if(['context_length_exceeded','context_window_exceeded','input_too_long'].includes(code)||
 /maximum context length|context (length|window).*(exceed|too (long|large))|input.*exceeds.*context/.test(text))return 'context_exceeded';
 return null; // Not every HTTP 400/500, timeout, rate limit or authentication error.
}
export function resolveOperationalCapacity({modelMaximum,runtimeWindow,configuredWindow,defaultWindow,events=[],now=Date.now()}){
 const base=valid(configuredWindow)?configuredWindow:valid(runtimeWindow)?runtimeWindow:valid(defaultWindow)?defaultWindow:null;
 const declared=base??(valid(modelMaximum)?modelMaximum:null);
 if(!declared)throw Error('Operational context limit is unknown');
 let window=valid(modelMaximum)?Math.min(declared,modelMaximum):declared;
 if(valid(runtimeWindow))window=Math.min(window,runtimeWindow);
 const active=events.filter(e=>e.kind==='failure'&&e.at<=now&&e.expiresAt>now&&valid(e.ceiling));
 const estimateScale=Math.max(1,...events.filter(e=>e.kind==='calibration'&&e.at<=now&&e.expiresAt>now&&Number.isFinite(e.ratio)&&e.ratio>=1&&e.ratio<=32).map(e=>e.ratio));
 for(const e of active)window=Math.min(window,e.ceiling);
 return {window,modelMaximum:valid(modelMaximum)?modelMaximum:null,
  source:active.length?'observed_capacity_constraint':valid(configuredWindow)?'explicit_server_profile':valid(runtimeWindow)?'server_runtime':valid(defaultWindow)?'conservative_server_profile':'provider_metadata',
  memorySafetyVerified:false,requestMarginRatio:.05,estimateScale,
  constraintExpiresAt:active.length?Math.min(...active.map(e=>e.expiresAt)):null};
}
export function capacityFailure({window,failedTokens,events=[],reason,now=Date.now(),countKind='estimated'}){
 if(!valid(window)||!['memory_exhausted','context_exceeded'].includes(reason))throw Error('Invalid capacity failure');
 const failed=valid(failedTokens)?failedTokens:window;
 const successes=events.filter(e=>e.kind==='success'&&e.at<=now&&now-e.at<24*3600000&&valid(e.tokens)&&e.tokens<failed);
 const known=Math.max(0,...successes.map(e=>e.tokens));
 // A tiny successful prompt does not establish a useful upper capacity bound.
 const ceiling=Math.max(512,Math.floor(Math.min(window*.65,failed*.8,known>=window*.5?known:Infinity)));
 return {kind:'failure',at:now,expiresAt:now+CAPACITY_FAILURE_TTL_MS,ceiling,failedTokens:failed,reason,countKind};
}
export class CapacityRegistry{
 constructor(root){this.root=root;}
 folder(key){if(!/^[a-f0-9]{64}$/.test(key))throw Error('Invalid capacity identity');return path.join(this.root,key);}
 async read(key){
  const folder=this.folder(key);let names;try{names=await fs.readdir(folder);}catch(e){if(e.code==='ENOENT')return [];throw e;}
  // Immutable small event files avoid lost updates between host processes.
  const selected=['success','failure','calibration'].flatMap(kind=>names.filter(n=>n.startsWith(kind+'-')&&/^[a-z]+-\d+-[a-f0-9-]+\.json$/.test(n)).sort().slice(-128));
  const rows=await Promise.all(selected.map(async n=>{try{return JSON.parse(await fs.readFile(path.join(folder,n),'utf8'));}catch(e){if(e.code==='ENOENT')return null;throw e;}}));
  return rows.filter(Boolean);
 }
 async append(key,event){
  const folder=this.folder(key);await fs.mkdir(folder,{recursive:true,mode:0o700});
  if(!['success','failure','calibration'].includes(event.kind))throw Error('Invalid capacity event');
  const name=event.kind+'-'+String(event.at).padStart(16,'0')+'-'+randomUUID()+'.json';const tmp=path.join(folder,'.'+name);
  const f=await fs.open(tmp,'wx',0o600);try{await f.writeFile(JSON.stringify(event));await f.sync();}finally{await f.close();}
  await fs.rename(tmp,path.join(folder,name));
  // Keep bounded telemetry, not prompts, credentials, or document bodies.
  const names=(await fs.readdir(folder)).filter(n=>n.startsWith(event.kind+'-')&&/^[a-z]+-\d+-[a-f0-9-]+\.json$/.test(n)).sort();
  await Promise.all(names.slice(0,-128).map(n=>fs.rm(path.join(folder,n),{force:true})));
 }
 async resolve(key,options){return resolveOperationalCapacity({...options,events:await this.read(key)});}
 async success(key,tokens){
  if(!valid(tokens))return;
  const events=await this.read(key),now=Date.now();
  if(events.some(e=>e.kind==='success'&&e.tokens>=tokens&&now-e.at<24*3600000))return;
  await this.append(key,{kind:'success',tokens,at:now});
 }
 async failure(key,options){const event=capacityFailure({...options,events:await this.read(key)});await this.append(key,event);return event;}
 async calibrate(key,actual,estimated){
  if(!valid(actual)||!valid(estimated))return 1;
  const now=Date.now(),events=await this.read(key);
  const previous=resolveOperationalCapacity({defaultWindow:65536,events,now}).estimateScale;
  const ratio=Math.min(32,Math.max(1,Math.ceil(actual/estimated*100)/100));
  if(ratio>previous)await this.append(key,{kind:'calibration',at:now,expiresAt:now+24*3600000,ratio,actualInputTokens:actual,rawEstimatedTokens:estimated});
  return Math.max(previous,ratio);
 }
}
