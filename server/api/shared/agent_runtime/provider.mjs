import {modelFetch} from './http.mjs';
import {digest} from './store.mjs';
import {randomUUID} from 'node:crypto';
import {countWithLMStudio} from './lmstudio-tokenizer.mjs';
import {geminiRequest,geminiUsage} from './gemini.mjs';
const TOKENIZE_FIELDS=['model','messages','tools','add_generation_prompt','continue_final_message','add_special_tokens',
  'chat_template','chat_template_kwargs','response_format','media_io_kwargs','mm_processor_kwargs',
  'reasoning_effort','tool_choice','parallel_tool_calls'];
const RESPONSES_INPUT_FIELDS=['model','instructions','input','tools','tool_choice','parallel_tool_calls',
  'reasoning','text','truncation','conversation','previous_response_id','prompt'];
const pick=(body,fields)=>Object.fromEntries(fields.filter(key=>body[key]!==undefined).map(key=>[key,body[key]]));
const wireMessage=(message,reasoningField)=>{
  const wire=Object.fromEntries(Object.entries(message).filter(([key])=>!key.startsWith('_')));
  if(message.role==='assistant'){
    const reasoning=message.reasoning_content || message.reasoning;
    delete wire.reasoning_content;delete wire.reasoning;
    if(reasoning)wire[reasoningField]=reasoning;
  }
  return wire;
};
const incomplete=(reason,details={})=>Object.assign(Error(`Incomplete provider generation: ${reason}`),{
  code:'PROVIDER_GENERATION_INCOMPLETE',origin:'provider_output',
  outputLimit:['length','max_output_tokens'].includes(reason),finishReason:reason,...details});
const protocolError=(message,details={})=>Object.assign(Error(message),{
  code:'PROVIDER_PROTOCOL_ERROR',origin:'provider_protocol',capacityError:false,...details});
const responseText=value=>(value?.output || []).filter(item=>item.type==='message')
  .flatMap(item=>item.content || []).filter(part=>part.type==='output_text').map(part=>part.text).join('');
export const responseMessages=items=>(items || []).flatMap((item,index)=>{
  if(item.type!=='message')return [];
  const text=(item.content || []).filter(part=>part.type==='output_text').map(part=>part.text).join('');
  return text?[{id:item.id || String(index),phase:item.phase,text}]:[];
});
const responseSummary=value=>(value?.output || []).filter(item=>item.type==='reasoning')
  .flatMap(item=>item.summary || []).filter(part=>part.type==='summary_text').map(part=>part.text).join('\n\n');
function validateToolCalls(toolCalls,finishReason,usage){
  if(!Array.isArray(toolCalls))throw protocolError('Provider tool calls must be an array',{finishReason,usage});
  if(finishReason==='tool_calls'&&!toolCalls.length)
    throw protocolError('Provider indicated tool calls but returned none',{finishReason,usage});
  if(toolCalls.some(call=>!call?.id||!call.function?.name))
    throw protocolError('Provider returned an incomplete tool call',{finishReason,usage});
}

// Private reasoning has no legitimate user-facing "repeat this text" contract.
// Stop only a long, perfectly periodic tail; ordinary reused phrases and public
// tables/code are unaffected. Bounded storage and periodic checks keep this cheap.
class ReasoningRepeatWatch {
  tail='';sinceCheck=0;
  feed(text){
    this.tail=(this.tail+text).slice(-4096);this.sinceCheck+=text.length;
    if(this.tail.length<2048||this.sinceCheck<256)return false;
    this.sinceCheck=0;
    if(!this.tail.trim())return false;
    for(let period=1;period<=128;period++){
      let repeated=true;
      for(let i=period;i<this.tail.length;i++)if(this.tail[i]!==this.tail[i-period]){repeated=false;break;}
      if(repeated)return true;
    }
    return false;
  }
}

function responsesInput(messages){
  const input=[];
  for(const message of messages){
    if(message.role==='system')continue;
    if(message.role==='assistant'&&message._responseItems?.length){input.push(...message._responseItems);continue;}
    if(message.role==='tool'){
      input.push({type:'function_call_output',call_id:message.tool_call_id,output:message.content});continue;
    }
    if(message.content){
      const content=Array.isArray(message.content)?message.content.map(part=>part.type==='image_url'
        ?{type:'input_image',image_url:part.image_url.url}
        :{type:message.role==='assistant'?'output_text':'input_text',text:part.text})
        :[{type:message.role==='assistant'?'output_text':'input_text',text:message.content}];
      input.push({role:message.role,content});
    }
    for(const call of message.tool_calls || [])input.push({type:'function_call',call_id:call.id,name:call.function.name,arguments:call.function.arguments});
  }
  return input;
}

async function* events(body,idleTimeoutMs,onIdle,firstEventTimeoutMs){
  const decoder=new TextDecoder();let pending='',deadline=Date.now()+firstEventTimeoutMs;
  const iterator=body[Symbol.asyncIterator]();
  try{
    for(;;){
      let timer;
      const next=await Promise.race([iterator.next(),new Promise((_,reject)=>{
        timer=setTimeout(()=>{
          const error=Object.assign(Error('Model response stream idle timeout'),{code:'MODEL_STREAM_IDLE_TIMEOUT',origin:'transport'});
          onIdle(error);reject(error);
        },Math.max(0,deadline-Date.now()));
      })]).finally(()=>clearTimeout(timer));
      if(next.done)break;
      const value=next.value;
      pending+=decoder.decode(value,{stream:true});
      let end;
      while((end=pending.indexOf('\n'))>=0){
        const line=pending.slice(0,end).trim();pending=pending.slice(end+1);
        if(!line.startsWith('data:'))continue;
        const raw=line.slice(5).trim();
        if(raw){deadline=Date.now()+idleTimeoutMs;yield raw==='[DONE]'?{_streamDone:true}:JSON.parse(raw);}
      }
    }
    pending+=decoder.decode();
    const line=pending.trim();
    if(line.startsWith('data:')){const raw=line.slice(5).trim();if(raw==='[DONE]')yield {_streamDone:true};else if(raw)yield JSON.parse(raw);}
  }finally{iterator.return?.().catch(()=>{});}
}

export class ModelProvider {
  constructor({baseUrl,model,headers={},mode='chat_completions',contextWindow,fetchImpl=modelFetch,options={},reasoningField='reasoning_content',signal,timeoutMs=1200000,idleTimeoutMs=300000,firstEventTimeoutMs=timeoutMs,tokenization=null,tokenizeTimeoutMs=15000,tokenizationApiToken,reasoningSummaries=false}){
    if(!['reasoning','reasoning_content'].includes(reasoningField))throw Error('Unsupported reasoning replay field');
    Object.assign(this,{baseUrl:baseUrl.replace(/\/$/,''),model,headers,mode,contextWindow,fetch:fetchImpl,options,reasoningField,signal,timeoutMs,idleTimeoutMs,firstEventTimeoutMs,tokenization,tokenizeTimeoutMs,tokenizationApiToken,reasoningSummaries});
    this.supportsOutputLimit=mode!=='codex_responses';
    this.inputTokenCounts=new Map();
  }
  requestBody({messages,tools=[],maxOutputTokens,showSummary=false}){
    const responses=this.mode!=='chat_completions';
    const body=responses?{
      model:this.model,instructions:messages.filter(m=>m.role==='system').map(m=>m.content).join('\n'),
      input:responsesInput(messages),stream:true,store:false,include:['reasoning.encrypted_content'],
      ...(this.mode==='responses'?{max_output_tokens:maxOutputTokens}:{}),
      tools:tools.map(t=>({type:'function',...t.function,strict:false}))
    }:{model:this.model,messages:messages.map(message=>wireMessage(message,this.reasoningField)),stream:true,
      stream_options:{include_usage:true},...(tools.length?{tools}:{}),max_tokens:maxOutputTokens};
    Object.assign(body,this.options);
    if(responses&&showSummary&&this.reasoningSummaries&&body.reasoning?.effort!=='none'&&
      /^(gpt-[56]|o[34])(?:[.-]|$)/i.test(this.model)&&!/(?:^|-)chat(?:-|$)/i.test(this.model))
      body.reasoning={...body.reasoning,summary:'auto'};
    return body;
  }
  tokenizeBody(body){
    const payload={...pick(body,TOKENIZE_FIELDS),return_token_strs:false};
    // ChatCompletionRequest translates reasoning effort into template kwargs;
    // TokenizeChatRequest does not. Mirror that generic rendering convention
    // without changing generation settings or naming particular models.
    if(body.reasoning_effort!=null&&body.reasoning_effort!=='auto'){
      payload.chat_template_kwargs={...body.chat_template_kwargs,reasoning_effort:body.reasoning_effort};
      if(!Object.hasOwn(payload.chat_template_kwargs,'enable_thinking'))
        payload.chat_template_kwargs.enable_thinking=body.reasoning_effort!=='none';
    }
    return payload;
  }
  tokenCountKey(body,gemini){
    if(gemini)return digest([gemini.payload,gemini.replayedThoughtTokens]);
    return digest(this.tokenization==='openai'?pick(body,RESPONSES_INPUT_FIELDS):this.tokenizeBody(body));
  }
  async countInputTokens(request){
    if(this.tokenization==='openai'?this.mode!=='responses':
      !['vllm','lmstudio','google'].includes(this.tokenization)||this.mode!=='chat_completions')return null;
    this.signal?.throwIfAborted();
    if(this.tokenizeUnavailable)return {fallbackReason:this.tokenizeUnavailable};
    const body=this.requestBody(request);
    const gemini=this.tokenization==='google'
      ?geminiRequest(this.baseUrl,body,this.headers,request.messages,this.reasoningSummaries&&request.showSummary):null;
    if(gemini?.fallbackReason)return gemini;
    if(gemini?.uncountedThoughts)return {fallbackReason:'gemini_signed_thoughts_usage_unavailable'};
    const key=this.tokenCountKey(body,gemini);
    if(this.inputTokenCounts.has(key))return this.inputTokenCounts.get(key);
    let result;
    if(this.tokenization==='lmstudio'){
      const auth=Object.entries(this.headers).find(([key])=>key.toLowerCase()==='authorization')?.[1];
      const apiToken=this.tokenizationApiToken ?? String(auth || '').replace(/^Bearer\s+/i,'');
      result=await countWithLMStudio({body,baseUrl:this.baseUrl,apiToken,signal:this.signal,timeoutMs:this.tokenizeTimeoutMs});
    }else{
      result=await this.countRemoteInput(body,gemini);
    }
    if(result.fallbackReason){
      if(result.fallbackReason==='http_404'&&this.tokenization!=='google')this.tokenizeUnavailable=result.fallbackReason;
      return result;
    }
    this.inputTokenCounts.set(key,result);
    if(this.inputTokenCounts.size>4)this.inputTokenCounts.delete(this.inputTokenCounts.keys().next().value);
    return result;
  }
  async countRemoteInput(body,gemini){
    const backend=this.tokenization;
    let endpoint;
    if(gemini)endpoint={url:gemini.url+':countTokens',headers:gemini.headers,
      payload:{generateContentRequest:{model:gemini.model,...gemini.payload}}};
    else if(backend==='openai')endpoint={url:this.baseUrl+'/responses/input_tokens',headers:this.headers,payload:pick(body,RESPONSES_INPUT_FIELDS)};
    else endpoint={url:this.baseUrl.replace(/\/v1$/,'')+'/tokenize',headers:this.headers,payload:this.tokenizeBody(body)};
    if(endpoint.fallbackReason)return endpoint;
    try{
      const response=await this.fetch(endpoint.url,{
        method:'POST',headers:{'content-type':'application/json',...endpoint.headers},body:JSON.stringify(endpoint.payload),
        signal:AbortSignal.any([AbortSignal.timeout(this.tokenizeTimeoutMs),...(this.signal?[this.signal]:[])])});
      if(!response.ok){
        if(backend==='vllm'&&[401,403].includes(response.status))throw Object.assign(Error('vLLM tokenization authorization failed'),{status:response.status,code:'TOKENIZE_AUTH_ERROR',origin:'provider_error'});
        return {fallbackReason:'http_'+response.status};
      }
      const value=await response.json();
      const count=backend==='google'?value.totalTokens:backend==='openai'?value.input_tokens:value.count;
      if(!Number.isSafeInteger(count)||count<0||Array.isArray(value.tokens)&&value.tokens.length!==count)
        return {fallbackReason:'invalid_response'};
      if(backend==='google')return {count:count+gemini.replayedThoughtTokens,
        source:gemini.replayedThoughtTokens?'gemini_count_tokens_plus_reported_thoughts':'gemini_count_tokens'};
      if(backend==='openai')return {count,source:'openai_input_tokens'};
      return {count,source:'vllm_tokenize',
        maxModelLen:Number.isSafeInteger(value.max_model_len)&&value.max_model_len>0?value.max_model_len:null};
    }catch(error){
      if(this.signal?.aborted)throw this.signal.reason || error;
      if(error.code==='TOKENIZE_AUTH_ERROR')throw error;
      return {fallbackReason:error.name==='TimeoutError'?'timeout':'request_failed'};
    }
  }
  verifyInputCount(body,usage,gemini){
    if(!this.inputTokenCounts.size)return undefined;
    const counted=this.inputTokenCounts.get(this.tokenCountKey(body,gemini));
    const actual=usage?.prompt_tokens ?? usage?.input_tokens;
    if(!counted||!Number.isSafeInteger(actual)||actual<0)return undefined;
    const status=actual===counted.count?'matched':'mismatch';
    if(status==='mismatch'){
      // A server/template version can render a request differently. Do not
      // continue advertising that count as authoritative for this transport.
      this.tokenizeUnavailable='usage_mismatch';this.inputTokenCounts.clear();
    }
    return {status,counted:counted.count,actual};
  }
  async complete({messages,tools=[],maxOutputTokens,onDelta=()=>{},onReasoning=()=>{},onReasoningSummary}){
    const responses=this.mode!=='chat_completions';
    const showSummary=Boolean(onReasoningSummary);
    const body=this.requestBody({messages,tools,maxOutputTokens,showSummary});
    const candidate=this.tokenization==='google'
      ?geminiRequest(this.baseUrl,body,this.headers,messages,this.reasoningSummaries&&showSummary):null;
    const gemini=candidate&&!candidate.fallbackReason?candidate:null;
    const cancellation=new AbortController();
    const requestSignal=AbortSignal.any([cancellation.signal,AbortSignal.timeout(this.timeoutMs),...(this.signal?[this.signal]:[])]);
    let response;
    try{response=await this.fetch(gemini?gemini.url+':streamGenerateContent?alt=sse':this.baseUrl+(responses?'/responses':'/chat/completions'),{
      method:'POST',headers:{'content-type':'application/json',...(gemini?.headers ?? this.headers)},
      body:JSON.stringify(gemini?.payload ?? body),signal:requestSignal});}
    catch(error){
      if(!this.signal?.aborted)error.origin ||= 'transport';
      const code=error.code || error.cause?.code;
      if(typeof code==='string'&&/^[A-Z_0-9]+$/.test(code)){error.transportCode=code;error.message+=' ['+code+']';}
      throw error;
    }
    if(!response.ok){
      const raw=await response.text();let code='',message='';
      try{
        const value=JSON.parse(raw).error;
        if(typeof value==='string')message=value;
        else {code=value?.code || '';message=value?.message || '';}
      }catch{message=raw;}
      const requestedSummary=body.reasoning?.summary==='auto'||gemini?.payload.generationConfig?.thinkingConfig?.includeThoughts;
      if(this.reasoningSummaries&&requestedSummary&&[400,403].includes(response.status)&&
        /reasoning[_ .-]?summar|thinking\s+summar|include[_ ]?thoughts/i.test(message)){
        this.reasoningSummaries=false;
        return this.complete({messages,tools,maxOutputTokens,onDelta,onReasoning,onReasoningSummary});
      }
      const error=this.providerError({code,message},'Model request failed');
      error.message=`Model request failed (${response.status}): ${error.message}`;error.status=response.status;
      throw error;
    }
    const json=(response.headers?.get('content-type') || '').includes('application/json')||!response.body;
    if(!gemini&&json){
      const value=await response.json();
      if(value.error||value.status==='failed')throw this.providerError(value.error,'Provider generation failed');
      const finishReason=responses?value.status:value.choices?.[0]?.finish_reason;
      const message=value.choices?.[0]?.message || {};
      const text=responses?responseText(value):(message.content || '');
      const failed=reason=>incomplete(reason,{usage:value.usage,partialText:text,
        partialToolCall:Boolean(message.tool_calls?.length||value.output?.some(item=>item.type==='function_call')),
        tokenCountVerification:this.verifyInputCount(body,value.usage)});
      if(value.status&&value.status!=='completed')throw failed(value.incomplete_details?.reason || value.status);
      if(!responses&&!['stop','tool_calls'].includes(finishReason)){
        if(finishReason)throw failed(finishReason);
        throw protocolError('Provider response has no completion reason',{usage:value.usage});
      }
      const toolCalls=responses?(value.output || []).filter(i=>i.type==='function_call').map(i=>({id:i.call_id,type:'function',function:{name:i.name,arguments:i.arguments}})):(message.tool_calls || []);
      validateToolCalls(toolCalls,finishReason,value.usage);
      if(responses){
        for(const item of responseMessages(value.output))onDelta(item.text,item);
      }else if(text)onDelta(text);
      const reasoning=message.reasoning_content || message.reasoning || '';
      if(reasoning)onReasoning(reasoning);
      const summary=responses?responseSummary(value):'';
      if(summary)onReasoningSummary?.(summary);
      return {text,toolCalls,usage:value.usage,reasoning,finishReason,responseItems:responses?value.output:[],
        tokenCountVerification:this.verifyInputCount(body,value.usage)};
    }
    let text='',reasoning='',usage=null,finished=false,finishReason=null,responseItems=[],failure=null;const calls=new Map();
    let startedFunctionCall=false,receivedSummary=false,summaryIndex=null;
    const messagePhases=new Map();
    const streamedMessages=new Set();
    const reasoningWatch=new ReasoningRepeatWatch();
    const geminiParts=[];
    // A server can flush headers before a long prefill. The short inter-event
    // deadline starts only after data arrives; the overall request deadline
    // still bounds both phases and cannot be extended by heartbeats.
    try{for await(const event of json?[await response.json()]:events(response.body,this.idleTimeoutMs,error=>cancellation.abort(error),this.firstEventTimeoutMs)){
      if(gemini){
        usage=geminiUsage(event.usageMetadata) || usage;
        if(event.error)throw this.providerError(event.error,'Gemini stream returned an error');
        const choice=event.candidates?.[0];
        for(const part of choice?.content?.parts || []){
          const previous=geminiParts.at(-1);
          if(typeof part.text==='string'&&typeof previous?.text==='string'&&
            Boolean(previous.thought)===Boolean(part.thought)&&!previous.thoughtSignature&&!part.thoughtSignature)
            previous.text+=part.text;
          else geminiParts.push({...part});
          if(part.thought&&part.text){
            if(reasoningWatch.feed(part.text))throw Object.assign(Error('Provider reasoning entered an exact repetition loop; generation cancelled'),{
              code:'generation_repetition',origin:'provider_output',capacityError:false,usage,tokenUsageIncomplete:!usage});
            reasoning+=part.text;onReasoning(part.text);onReasoningSummary?.(part.text);
          }
          else if(part.text){text+=part.text;onDelta(part.text);}
          if(part.functionCall){
            const {name,args,id}=part.functionCall;
            const callId=id || 'call_'+randomUUID();
            calls.set(callId,{id:callId,type:'function',function:{name,arguments:JSON.stringify(args || {})}});
          }
        }
        const reason=choice?.finishReason || event.promptFeedback?.blockReason;
        if(reason){
          finished=true;
          if(reason==='STOP')finishReason=calls.size?'tool_calls':'stop';
          else failure=incomplete(reason==='MAX_TOKENS'?'length':reason);
        }
      }else if(responses){
        if(event.type==='response.output_item.added'&&event.item?.type==='message'){
          messagePhases.set(event.item.id || String(event.output_index),event.item.phase);
        }
        if(event.type==='response.output_text.delta'&&event.delta){
          const id=event.item_id || (event.output_index===undefined?null:String(event.output_index));
          text+=event.delta;
          if(id!==null)streamedMessages.add(id);
          onDelta(event.delta,id===null?undefined:{id,phase:messagePhases.get(id)});
        }
        if(event.type==='response.reasoning_summary_text.delta'&&event.delta){
          const index=`${event.output_index}:${event.summary_index}`;
          if(receivedSummary&&summaryIndex!==index)onReasoningSummary?.('\n\n');
          onReasoning(event.delta);onReasoningSummary?.(event.delta);
          receivedSummary=true;summaryIndex=index;
        }
        if(['response.failed','response.incomplete','error'].includes(event.type)){
          usage=event.response?.usage || usage;finished=true;
          failure=event.type==='response.incomplete'
            ?incomplete(event.response?.incomplete_details?.reason || event.type,{
              partialToolCall:event.response?.output?.some(item=>item.type==='function_call')})
            :this.providerError(event.error || event.response?.error,event.type);
          if(failure.outputLimit)text=responseText(event.response) || text;
        }
        if(event.type==='response.completed'){
          const value=event.response;
          finishReason=value.status || 'completed';
          if(value.status&&value.status!=='completed')failure=incomplete(value.incomplete_details?.reason || value.status);
          usage=value.usage;finished=true;
          responseItems=value.output || [];
          if(!receivedSummary){const summary=responseSummary(value);if(summary)onReasoningSummary?.(summary);}
          if(!text||streamedMessages.size){
            for(const item of responseMessages(responseItems)){
              if(!streamedMessages.has(item.id))onDelta(item.text,item);
            }
          }
          text=responseText(value)||text;
          for(const item of value.output || [])if(item.type==='function_call')calls.set(item.call_id,{id:item.call_id,type:'function',function:{name:item.name,arguments:item.arguments}});
        }
        if(event.type==='response.output_item.added'&&event.item?.type==='function_call')startedFunctionCall=true;
        if(event.type==='response.output_item.done' && event.item?.type==='function_call'){
          const item=event.item;calls.set(item.call_id,{id:item.call_id,type:'function',function:{name:item.name,arguments:item.arguments}});
        }
      }else{
        // [DONE] closes the SSE envelope; it does not establish that a model
        // generation completed. Require the choice's terminal reason as well.
        usage=event.usage || usage;
        if(event.error)throw this.providerError(event.error,'Provider stream returned an error');
        for(const choice of event.choices || []){
          const delta=choice.delta || {};
          const thought=delta.reasoning_content || delta.reasoning || '';
          if(thought&&reasoningWatch.feed(thought))throw Object.assign(Error('Provider reasoning entered an exact repetition loop; generation cancelled'),{
            code:'generation_repetition',origin:'provider_output',capacityError:false,usage,tokenUsageIncomplete:!usage});
          reasoning+=thought;if(thought)onReasoning(thought);
          if(delta.content){text+=delta.content;onDelta(delta.content);}
          for(const part of delta.tool_calls || []){
            if(!calls.has(part.index))calls.set(part.index,{id:'',type:'function',function:{name:'',arguments:''}});
            const call=calls.get(part.index);call.id+=part.id || '';call.function.name+=part.function?.name || '';call.function.arguments+=part.function?.arguments || '';
          }
          if(choice.finish_reason){
            finishReason=choice.finish_reason;
            if(!['stop','tool_calls'].includes(choice.finish_reason))failure=incomplete(choice.finish_reason);
            finished=true;
          }
        }
      }
      if(responses&&finished||!responses&&event._streamDone)break;
    }}catch(error){cancellation.abort(error);throw error;}
    if(failure)throw Object.assign(failure,{usage,partialText:text,partialToolCall:Boolean(calls.size||startedFunctionCall||failure.partialToolCall),
      tokenCountVerification:failure.outputLimit?this.verifyInputCount(body,usage,gemini):undefined});
    if(!finished)throw protocolError('Model stream ended without a completion event',{usage,partialText:text});
    const toolCalls=[...calls.values()];
    validateToolCalls(toolCalls,finishReason,usage);
    if(geminiParts.length)responseItems=[{type:'gemini_content',parts:geminiParts,
      ...(usage?{thoughtTokens:usage.completion_tokens_details.reasoning_tokens}:{})}];
    return {text,toolCalls,usage,reasoning,finishReason,responseItems,tokenCountVerification:this.verifyInputCount(body,usage,gemini)};
  }
  providerError(value,fallback){
    let message=typeof value==='string'?value:String(value?.message || fallback);
    for(const [name,value]of Object.entries(this.headers))if(/authorization|api[-_]?key|token/i.test(name)){
      const secret=String(value).replace(/^Bearer\s+/i,'');if(secret.length>=8)message=message.split(secret).join('[redacted]');
    }
    const error=Error(message.slice(0,400));error.code=value?.code || '';error.origin='provider_error';
    error.capacityError=['context_length_exceeded','context_window_exceeded','input_too_long','out_of_memory'].includes(error.code)
      ||/maximum context length|context (length|window).*(exceed|too (long|large))|out of memory|input.*exceeds.*context/i.test(message);
    return error;
  }
}
