import {Worker,isMainThread,parentPort,workerData} from 'node:worker_threads';

const unsupported=reason=>({fallbackReason:reason});
const SDK_OBJECT_KEYS=new Set(['type','properties','required','additionalProperties','$defs']);
export function lmStudioInput(body){
  if(body.chat_template||body.response_format&&body.response_format.type!=='text')return unsupported('unsupported_template');
  const kwargs=body.chat_template_kwargs || {};
  if(Object.keys(kwargs).some(key=>!['enable_thinking','reasoning_effort'].includes(key)))return unsupported('unsupported_template_kwargs');
  const messages=[];
  for(const message of body.messages || []){
    if(!['system','user','assistant','tool'].includes(message.role))return unsupported('unsupported_message_role');
    // The pinned SDK Chat schema has no separate hidden-reasoning carrier or
    // raw-pixel token accounting. Do not silently discard either when counting.
    if(message.reasoning_content||message.reasoning)return unsupported('unsupported_reasoning_history');
    let parts=[];
    if(typeof message.content==='string')parts=[{type:'text',text:message.content}];
    else if(Array.isArray(message.content)){
      if(message.content.some(part=>part.type!=='text'))return unsupported('unsupported_media');
      parts=message.content.map(part=>({type:'text',text:part.text}));
    }else if(message.content!=null)return unsupported('unsupported_content');
    if(message.role==='tool'){
      messages.push({role:'tool',content:[{type:'toolCallResult',content:parts.map(part=>part.text).join(''),
        ...(message.tool_call_id?{toolCallId:message.tool_call_id}:{}),...(message.name?{name:message.name}:{})}]});continue;
    }
    for(const call of message.tool_calls || []){
      let args;try{args=JSON.parse(call.function.arguments || '{}');}catch{return unsupported('unsupported_tool_arguments');}
      if(!args||typeof args!=='object'||Array.isArray(args))return unsupported('unsupported_tool_arguments');
      parts.push({type:'toolCallRequest',toolCallRequest:{type:'function',name:call.function.name,arguments:args,...(call.id?{id:call.id}:{})}});
    }
    messages.push({role:message.role,content:parts});
  }
  const fields=[];
  const thinking=typeof kwargs.enable_thinking==='boolean'?kwargs.enable_thinking:
    body.reasoning_effort!=null&&body.reasoning_effort!=='auto'?body.reasoning_effort!=='none':null;
  if(thinking!==null)fields.push({key:'llm.prediction.reasoning.enableThinking',value:thinking});
  if(body.tool_choice!==undefined){
    if(!['auto','none','required'].includes(body.tool_choice))return unsupported('unsupported_tool_choice');
    fields.push({key:'llm.prediction.toolChoice',value:{type:'generic',mode:body.tool_choice}});
  }
  const toolDefinitions=[];
  for(const tool of body.tools || []){
    if(tool.type!=='function'||!tool.function)return unsupported('unsupported_tool_schema');
    const definition=structuredClone(tool);
    if(definition.function.parameters){
      // The OpenAI-compatible LM Studio endpoint projects these root keys out
      // while preparing its prompt. The SDK's schema accepts the projection.
      // Send the full schema for generation and verify against its usage.
      const {title,anyOf,...parameters}=definition.function.parameters;
      if(parameters.type!=='object'||Object.keys(parameters).some(key=>!SDK_OBJECT_KEYS.has(key)))
        return unsupported('unsupported_tool_schema');
      // JSON Schema's omitted properties is equivalent to an empty map, while
      // the pinned SDK requires the map explicitly.
      parameters.properties ??= {};
      definition.function.parameters=parameters;
    }
    toolDefinitions.push(definition);
  }
  return {history:{messages},toolDefinitions,fields};
}

export async function countWithLMStudio({body,baseUrl,apiToken='',signal,timeoutMs=15000}){
  signal?.throwIfAborted();
  const input=lmStudioInput(body);if(input.fallbackReason)return input;
  // LM Studio's SDK tokens have a defined shape. A proxy's generic HTTP key
  // cannot be silently substituted for SDK authentication.
  if(apiToken&&!/^sk-lm-[A-Za-z0-9]{8}:[A-Za-z0-9]{20}$/.test(apiToken))return unsupported('unsupported_sdk_auth');
  const url=new URL(baseUrl);
  if(!['http:','https:'].includes(url.protocol)||url.username||url.password||url.search||url.hash)throw Error('Invalid LM Studio endpoint');
  url.protocol=url.protocol==='https:'?'wss:':'ws:';url.pathname=url.pathname.replace(/\/v1\/?$/,'').replace(/\/$/,'');
  const env=Object.fromEntries(['NODE_EXTRA_CA_CERTS','SSL_CERT_FILE','NODE_USE_SYSTEM_CA'].filter(key=>process.env[key]).map(key=>[key,process.env[key]]));
  const worker=new Worker(new URL(import.meta.url),{workerData:{kind:'lmstudio_tokenize',baseUrl:url.toString().replace(/\/$/,''),apiToken,model:body.model,input},
    execArgv:[],env,stdout:true,stderr:true});
  worker.stdout.resume();worker.stderr.resume();
  let timer,onAbort;
  try{return await new Promise((resolve,reject)=>{
    onAbort=()=>reject(signal.reason);signal?.addEventListener('abort',onAbort,{once:true});
    timer=setTimeout(()=>resolve(unsupported('timeout')),timeoutMs);
    worker.once('message',resolve);
    worker.once('error',()=>resolve(unsupported('sdk_worker_failed')));
    worker.once('exit',()=>resolve(unsupported('sdk_worker_exited')));
    if(signal?.aborted)onAbort();
  });}finally{
    clearTimeout(timer);signal?.removeEventListener('abort',onAbort);await worker.terminate();
  }
}

if(!isMainThread&&workerData?.kind==='lmstudio_tokenize'){
  try{
    const {LMStudioClient,Chat}=await import('./lmstudio-sdk.bundle.mjs');
    const noop=()=>{};
    const client=new LMStudioClient({baseUrl:workerData.baseUrl,...(workerData.apiToken?{apiToken:workerData.apiToken}:{}),
      logger:{debug:noop,info:noop,warn:noop,error:noop,log:noop}});
    const model=client.llm.createDynamicHandle({identifier:workerData.model});
    // SDK 2.1.0's applyPromptTemplate has toolDefinitions but no public per-call
    // prediction config argument. Bind only verified template-affecting fields
    // through its pinned config stack; do not mutate the server's model config.
    model.internalKVConfigStack={layers:[{layerName:'apiOverride',config:{fields:workerData.input.fields}}]};
    const formatted=await model.applyPromptTemplate(Chat.from(workerData.input.history),{toolDefinitions:workerData.input.toolDefinitions});
    const count=await model.countTokens(formatted);
    parentPort.postMessage(Number.isSafeInteger(count)&&count>=0?{count,source:'lmstudio_sdk'}:unsupported('invalid_response'));
  }catch{parentPort.postMessage(unsupported('sdk_request_failed'));}
}
