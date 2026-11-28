// Application bindings deliberately call existing settings/dataset APIs.
export function selectedRoles(roles,read){
  const selected={};
  for(const role of roles){const field=read(role);if(field.checked){if(!field.value.trim())throw Error('설정할 모델을 선택하세요.');selected[role]=field.value.trim();}}
  if(!Object.keys(selected).length)throw Error('설정할 작업을 하나 이상 선택하세요.');return selected;
}
async function steps(tasks){
  const completed=[];
  for(const [label,run] of tasks){
    try{await run();completed.push(label);}
    catch(error){if(!completed.length)throw error;
      throw Error(`${completed.join(' · ')} 완료. ${label} 실패: ${error?.message||String(error)} 완료된 항목은 유지됩니다. 해당 작업의 체크를 해제하고 나머지만 다시 저장할 수 있습니다.`);}
  }
}
export async function saveCodmesSelection(value,request){
  const provider=value.provider==='ollama'?'ollama-local':value.provider;
  const tasks=[];
  if(value.roles.embedding)tasks.push(['임베딩 설정',()=>request('embedding_save',{embeddingsProvider:provider,openaiBaseUrl:value.baseUrl,
    openaiEmbedModel:value.roles.embedding,openaiEmbedDim:value.dimension,openaiApiKey:value.apiKey})]);
  if(value.roles.chat){
    tasks.push(['채팅 연결 인증',()=>request('auth_save',{provider,values:{apiKey:value.apiKey,baseUrl:value.baseUrl}})]);
    tasks.push(['채팅 모델 설정',()=>request('chat_save',{provider,model:value.roles.chat,baseUrl:value.baseUrl,apiMode:'chat_completions'})]);
  }
  await steps(tasks);
}
