export function geminiRequest(baseUrl, body, headers, messages, showSummary=false){
  const url=new URL(baseUrl);
  if(url.origin!=='https://generativelanguage.googleapis.com'||!/^\/v1(?:beta)?\/openai$/.test(url.pathname))
    return {fallbackReason:'unsupported_gemini_endpoint'};
  const model=body.model.replace(/^models\//,'');
  if(!/^[\w.-]+$/.test(model))return {fallbackReason:'unsupported_gemini_model'};
  const key=Object.entries(headers).find(([name])=>name.toLowerCase()==='authorization')?.[1]?.replace(/^Bearer\s+/i,'');
  const request={contents:[]};
  const system=[];
  const calls=new Map();
  let replayedThoughtTokens=0, uncountedThoughts=false;
  for(const [index,message] of body.messages.entries()){
    const stored=messages?.[index]?._responseItems?.find(item=>item.type==='gemini_content');
    const replay=stored?.parts;
    if(!replay&&(message.reasoning||message.reasoning_content))return {fallbackReason:'unsupported_reasoning_history'};
    const parts=[];
    const content=replay?[]:typeof message.content==='string'?[{type:'text',text:message.content}]:message.content || [];
    for(const item of content){
      if(item.type==='text'){
        if(item.text)parts.push({text:item.text});
      }else if(item.type==='image_url'){
        const data=/^data:(image\/[\w.+-]+);base64,(.+)$/.exec(item.image_url?.url || '');
        if(!data||['low','high'].includes(item.image_url.detail))return {fallbackReason:'unsupported_gemini_media'};
        parts.push({inlineData:{mimeType:data[1],data:data[2]}});
      }else return {fallbackReason:'unsupported_gemini_content'};
    }
    if(message.role==='system'||message.role==='developer'){
      if(parts.some(part=>!part.text))return {fallbackReason:'unsupported_gemini_system_content'};
      system.push(...parts);continue;
    }
    if(message.role==='tool'){
      const call=calls.get(message.tool_call_id);
      if(!call||typeof message.content!=='string')return {fallbackReason:'unsupported_gemini_tool_result'};
      let result;
      try{result=JSON.parse(message.content);}catch{result=message.content;}
      parts.splice(0,parts.length,{functionResponse:{...call,response:{output:result}}});
    }else if(message.role!=='user'&&message.role!=='assistant')return {fallbackReason:'unsupported_message_role'};
    if(replay){
      const recordedCalls=replay.filter(part=>part.functionCall);
      for(const [i,call] of (message.tool_calls || []).entries()){
        const original=recordedCalls[i]?.functionCall;
        if(!original||original.name!==call.function.name)return {fallbackReason:'unsupported_gemini_tool_call'};
        calls.set(call.id,{name:original.name,...(original.id?{id:original.id}:{})});
      }
      parts.push(...replay);
      // CountTokens sees the visible call but not the encrypted thoughts it
      // restores during generation. Only calls within the current user turn
      // can restore those tokens.
      if(replay.some(part=>part.functionCall&&part.thoughtSignature)){
        if(Number.isSafeInteger(stored.thoughtTokens)&&stored.thoughtTokens>=0)
          replayedThoughtTokens+=stored.thoughtTokens;
        else uncountedThoughts=true;
      }
    }
    for(const [callIndex,call] of (replay?[]:message.tool_calls || []).entries()){
      if(call.type!=='function'||!call.id)return {fallbackReason:'unsupported_gemini_tool_call'};
      let args;
      try{args=JSON.parse(call.function.arguments);}catch{return {fallbackReason:'unsupported_tool_arguments'};}
      if(!args||typeof args!=='object'||Array.isArray(args))return {fallbackReason:'unsupported_tool_arguments'};
      const part={functionCall:{name:call.function.name,args}};
      // OpenAI-compatible or imported histories may predate native Gemini
      // replay. Google's marker is only for a call without a saved signature.
      const signature=call.extra_content?.google?.thought_signature ??
        (callIndex===0&&!model.startsWith('gemini-2')?'skip_thought_signature_validator':null);
      if(signature)part.thoughtSignature=signature;
      if(call.extra_content?.google?.thought_signature)uncountedThoughts=true;
      calls.set(call.id,{name:call.function.name});
      parts.push(part);
    }
    if(parts.length){
      const role=message.role==='assistant'?'model':'user';
      if(message.role==='user'&&parts.some(part=>part.text)){
        replayedThoughtTokens=0;uncountedThoughts=false;
      }
      const previous=request.contents.at(-1);
      if(previous?.role===role)previous.parts.push(...parts);
      else request.contents.push({role,parts});
    }
  }
  if(system.length)request.systemInstruction={parts:system};
  if(body.tools?.length){
    if(body.tools.some(tool=>tool.type!=='function'||!tool.function))return {fallbackReason:'unsupported_gemini_tool_schema'};
    request.tools=[{functionDeclarations:body.tools.map(({function:fn})=>({
      name:fn.name,description:fn.description,...(fn.parameters?{parametersJsonSchema:fn.parameters}:{})
    }))}];
  }
  if(body.tool_choice!==undefined){
    const mode={auto:'AUTO',none:'NONE',required:'ANY'}[body.tool_choice];
    const name=body.tool_choice?.function?.name;
    if(!mode&&!name)return {fallbackReason:'unsupported_gemini_tool_choice'};
    request.toolConfig={functionCallingConfig:{mode:mode || 'ANY',...(name?{allowedFunctionNames:[name]}:{})}};
  }
  const config={};
  if(body.response_format?.type==='json_schema')
    Object.assign(config,{responseMimeType:'application/json',responseJsonSchema:body.response_format.json_schema.schema});
  else if(body.response_format?.type==='json_object')config.responseMimeType='application/json';
  else if(body.response_format&&body.response_format.type!=='text')return {fallbackReason:'unsupported_gemini_response_format'};
  const fields={temperature:'temperature',max_tokens:'maxOutputTokens',top_p:'topP',seed:'seed',
    stop:'stopSequences',presence_penalty:'presencePenalty',frequency_penalty:'frequencyPenalty'};
  for(const [openai,native] of Object.entries(fields))if(body[openai]!==undefined)
    config[native]=openai==='stop'&&typeof body.stop==='string'?[body.stop]:body[openai];
  const effort=body.reasoning_effort;
  if(effort&&effort!=='auto'){
    if(model.startsWith('gemini-2.5')){
      const budget={none:0,minimal:128,low:1024,medium:8192,high:24576}[effort];
      if(budget===undefined)return {fallbackReason:'unsupported_gemini_reasoning_effort'};
      config.thinkingConfig={thinkingBudget:budget};
    }else{
      const level={none:'MINIMAL',minimal:'MINIMAL',low:'LOW',medium:'MEDIUM',high:'HIGH'}[effort];
      if(!level)return {fallbackReason:'unsupported_gemini_reasoning_effort'};
      config.thinkingConfig={thinkingLevel:level};
    }
  }
  if(showSummary&&effort!=='none'&&/^gemini-(2\.5|[34])(?:[.-]|$)/.test(model))
    config.thinkingConfig={...config.thinkingConfig,includeThoughts:true};
  if(body.extra_body||body.parallel_tool_calls===false)return {fallbackReason:'unsupported_gemini_options'};
  if(Object.keys(config).length)request.generationConfig=config;
  return {url:url.origin+url.pathname.replace(/\/openai$/,'')+'/models/'+model,
    model:'models/'+model,headers:key?{'x-goog-api-key':key}:{},payload:request,replayedThoughtTokens,uncountedThoughts};
}

export function geminiUsage(metadata){
  if(!metadata)return null;
  return {prompt_tokens:metadata.promptTokenCount,
    completion_tokens:(metadata.candidatesTokenCount || 0)+(metadata.thoughtsTokenCount || 0),
    completion_tokens_details:{reasoning_tokens:metadata.thoughtsTokenCount || 0},
    total_tokens:metadata.totalTokenCount};
}
