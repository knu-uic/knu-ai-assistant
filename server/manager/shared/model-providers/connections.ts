import {bindProviderInstall,escapeHtml as h,providerDefaults,providerNames,providers,type Provider,type ProviderDownloads} from './providers';
import {selectedRoles} from './settings.mjs';
export type Role='chat'|'embedding';
export type Connection={provider:string;model:string;baseUrl:string;enabled?:boolean};
export type ModelSelection={provider:string;baseUrl:string;apiKey:string;roles:Partial<Record<Role,string>>;dimension?:number};
type Scope={id:string;pin:string};
export async function mountModelConnections(root:HTMLElement,host:{
  profiles:{id:string;name:string;locked?:boolean}[];
  read:(scope:Scope)=>Promise<Partial<Record<Role,Connection>>>;
  save:(selection:ModelSelection,scope:Scope)=>Promise<void>;
  run:(id:string,request:Record<string,unknown>)=>Promise<any>;
  downloads:ProviderDownloads;
}){
  root.classList.add('model-connections');
  root.innerHTML=`<h3>프로필별 로컬 모델 설정</h3><p class="muted">프로그램 설치와 별도로, 선택한 프로필에 사용할 모델을 저장합니다. Codex Auth·API 연결은 기존 클라이언트 모델 설정에서 관리합니다.</p>
    <div class="model-connection-fields"><label>내 프로필<select data-profile>${host.profiles.map(profile=>`<option value="${h(profile.id)}">${h(profile.name)}${profile.locked?' · PIN 필요':''}</option>`).join('')}</select></label><label>프로필 PIN<input data-pin type="password" autocomplete="off" placeholder="잠긴 프로필만 입력"/></label></div>
    <div class="model-connection-actions"><button type="button" class="ghost" data-read>기존 설정 불러오기</button></div>
    <div class="model-connection-fields"><label>제공자<select data-provider>${providers.map(provider=>`<option value="${provider}">${providerNames[provider]}</option>`).join('')}</select></label><label>서버 주소<input data-base type="url"/></label></div><label>API 키<input data-key type="password" autocomplete="off" placeholder="모델 서버 인증을 켠 경우만 입력"/></label>
    ${(['chat','embedding'] as Role[]).map(role=>`<div class="model-connection-role"><label><input type="checkbox" data-role="${role}"/>${role==='chat'?'채팅 답변':'임베딩'}</label><select data-model="${role}" aria-label="${role==='chat'?'채팅':'임베딩'} 모델"><option value="">모델 선택</option></select><small data-existing="${role}"></small></div>`).join('')}
    <div class="model-connection-actions"><button type="button" class="ghost" data-models>모델 목록 새로고침</button><button type="button" data-save>연결 검사·저장</button></div><div class="model-connection-feedback" data-feedback role="status"></div>`;
  const el=<T extends HTMLElement>(selector:string)=>root.querySelector<T>(selector)!;
  const provider=el<HTMLSelectElement>('[data-provider]'),base=el<HTMLInputElement>('[data-base]'),key=el<HTMLInputElement>('[data-key]');
  let current:Partial<Record<Role,Connection>>={},loaded=false,busy=false;
  const scope=()=>({id:el<HTMLSelectElement>('[data-profile]').value,pin:el<HTMLInputElement>('[data-pin]').value});
  const feedback=(message:string,error=false)=>{el('[data-feedback]').textContent=message;el('[data-feedback]').classList.toggle('error',error);};
  const guard=(fn:()=>Promise<void>)=>async()=>{if(busy)return;busy=true;root.querySelectorAll<HTMLButtonElement|HTMLInputElement|HTMLSelectElement>('button,input,select').forEach(node=>node.disabled=true);
    try{await fn();}catch(error){feedback(error instanceof Error?error.message:String(error),true);}
    finally{busy=false;root.querySelectorAll<HTMLButtonElement|HTMLInputElement|HTMLSelectElement>('button,input,select').forEach(node=>node.disabled=false);}};
  async function refresh(){
    Object.assign(host.downloads.fields[provider.value as Provider],{baseUrl:base.value,apiKey:key.value});
    const state=await host.downloads.inspect(provider.value as Provider);
    for(const role of ['chat','embedding'] as Role[]){
      const select=el<HTMLSelectElement>(`[data-model="${role}"]`),previous=select.value;
      select.innerHTML='<option value="">모델 선택</option>'+state.models.filter((model:any)=>!model.type||(role==='embedding'?model.type!=='llm':model.type!=='embedding')).map((model:any)=>`<option value="${h(model.id)}">${h(model.id)}</option>`).join('');
      const wanted=previous||current[role]?.model;if(wanted&&state.models.some((model:any)=>model.id===wanted))select.value=wanted;
    }
    feedback(state.running?`모델 ${state.models.length}개 확인`:state.error||'모델 서버를 실행하세요.',!state.running);
  }
  async function read(){
    loaded=false;current=await host.read(scope());loaded=true;
    const first=current.chat||current.embedding,normalized=first?.provider==='ollama-local'?'ollama':first?.provider;
    provider.value=providers.includes(normalized as Provider)?normalized!:'ollama';base.value=first?.baseUrl&&normalized===provider.value?first.baseUrl:providerDefaults[provider.value as Provider];key.value='';
    for(const role of ['chat','embedding'] as Role[]){
      el<HTMLInputElement>(`[data-role="${role}"]`).checked=!current[role]?.model||current[role]?.enabled===false;
      el(`[data-existing="${role}"]`).textContent=current[role]?.model?`현재: ${current[role]!.provider} · ${current[role]!.model}`:'설정 없음';
      el<HTMLSelectElement>(`[data-model="${role}"]`).value='';
    }
    await refresh();
  }
  el<HTMLButtonElement>('[data-read]').onclick=guard(read);
  el<HTMLButtonElement>('[data-models]').onclick=guard(refresh);
  el<HTMLSelectElement>('[data-profile]').onchange=()=>{loaded=false;current={};el<HTMLInputElement>('[data-pin]').value='';feedback('선택한 프로필의 기존 설정을 먼저 불러오세요.');};
  provider.onchange=guard(async()=>{base.value=providerDefaults[provider.value as Provider];key.value='';for(const role of ['chat','embedding'])el<HTMLSelectElement>(`[data-model="${role}"]`).value='';await refresh();});
  el<HTMLButtonElement>('[data-save]').onclick=guard(async()=>{
    if(!loaded)throw Error('프로필의 기존 설정을 먼저 불러오세요.');
    const roles=selectedRoles(['chat','embedding'],role=>({checked:el<HTMLInputElement>(`[data-role="${role}"]`).checked,value:el<HTMLSelectElement>(`[data-model="${role}"]`).value}));
    const selection:ModelSelection={provider:provider.value,baseUrl:base.value,apiKey:key.value,roles};
    feedback('연결 검사 중…');
    const checks=await host.run(crypto.randomUUID(),{action:'verify',...selection,requiredDimension:1024});selection.dimension=checks.embedding?.dimension;
    await host.save(selection,scope());feedback('선택한 프로필에 저장했습니다.');
  });
  provider.value='ollama';base.value=providerDefaults.ollama;
  if(host.profiles.length&&!host.profiles[0].locked)await guard(read)();
  else feedback('프로필 PIN을 입력하고 기존 설정을 불러오세요.');
  if(root.isConnected)bindProviderInstall(provider,host.downloads,{connection:()=>({baseUrl:base.value,apiKey:key.value,model:el<HTMLSelectElement>('[data-model="chat"]').value}),watch:[base,key],onChanged:refresh});
}
