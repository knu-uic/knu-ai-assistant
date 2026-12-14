export type Provider = 'ollama' | 'lmstudio' | 'vllm';
export const providers:Provider[] = ['ollama','lmstudio','vllm'];
export const providerNames:Record<Provider,string> = {ollama:'Ollama',lmstudio:'LM Studio · llmster',vllm:'vLLM'};
export const providerDefaults:Record<Provider,string> = {ollama:'http://127.0.0.1:11434/v1',lmstudio:'http://127.0.0.1:1234/v1',vllm:'http://127.0.0.1:8000/v1'};
export type ProviderState = {provider:Provider;installed:boolean;running:boolean;models:{id:string;type?:string}[];installation:{available:boolean;message:string};error?:string;baseUrl?:string};
type ProviderConnection = {baseUrl:string;apiKey:string;model:string};
export type ProviderHost = {
  run:(id:string,request:Record<string,unknown>)=>Promise<any>;
  cancel:(id:string)=>Promise<unknown>;
  listen:(receive:(event:any)=>void)=>Promise<()=>void>;
};
export const escapeHtml=(value:unknown)=>String(value??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]!));
export function providerPresentation(state?:ProviderState){
  if(!state)return {label:'확인 중',install:false,start:false};
  return {label:state.running?'서버 실행 중':state.installed?'설치됨 · 서버 중지':'미설치',
    install:!state.installed&&state.installation.available,start:state.installed&&!state.running};
}
export function localProvider(value:string):Provider|null{
  const normalized=value==='ollama-local'?'ollama':value;
  return providers.includes(normalized as Provider)?normalized as Provider:null;
}

export function managedProvider(value:string,baseUrl:string):Provider|null{
  const provider=localProvider(value);
  if(!provider)return null;
  try{
    const url=new URL(baseUrl||providerDefaults[provider]);
    if(url.protocol==='http:'&&['localhost','127.0.0.1','[::1]'].includes(url.hostname)&&
      !url.username&&!url.password&&!url.search&&!url.hash&&['','/','/v1','/v1/'].includes(url.pathname))return provider;
  }catch{/* The model API reports invalid URLs. */}
  return null;
}

// One controller per application keeps progress when the operator changes tabs.
// Inspecting/mounting never installs, starts a server, or saves role settings.
export class ProviderDownloads {
  host:ProviderHost;
  states:Partial<Record<Provider,ProviderState>>={};
  private connections=new Map<string,ProviderState>();
  fields=Object.fromEntries(providers.map(provider=>[provider,{baseUrl:providerDefaults[provider],apiKey:'',model:''}])) as Record<Provider,{baseUrl:string;apiKey:string;model:string}>;
  pending:{id:string;provider?:Provider;action:string}|null=null;
  feedback:{message:string;error?:boolean;bytes?:number;total?:number}={message:''};
  listeners=new Set<()=>void>();
  private listening:Promise<unknown>|undefined;
  constructor(host:ProviderHost){this.host=host;}
  subscribe(receive:()=>void){this.listeners.add(receive);return()=>this.listeners.delete(receive);}
  private emit(){for(const receive of this.listeners)receive();}
  private listen(){return this.listening??=this.host.listen(event=>{
    if(event.id===this.pending?.id){this.feedback={...event.progress,error:false};this.emit();}
  }).catch(error=>{this.listening=undefined;throw error;});}
  async cancel(){if(this.pending)await this.host.cancel(this.pending.id);}
  async refresh(connections:Record<Provider,ProviderConnection>=this.fields){return this.perform('inspect_all',undefined,connections);}
  async inspect(provider:Provider){return this.perform('inspect',provider);}
  connectionState(provider:Provider,connection:{baseUrl:string;apiKey?:string}){
    const state=this.connections.get(this.connectionKey(provider,connection));
    return state?{...state,installed:this.states[provider]?.installed??state.installed}:undefined;
  }
  private connectionKey(provider:Provider,connection:{baseUrl:string;apiKey?:string}){
    return JSON.stringify([provider,(connection.baseUrl||providerDefaults[provider]).replace(/\/v1\/?$/,'').replace(/\/$/,''),connection.apiKey||'']);
  }
  private record(provider:Provider,state:ProviderState,request:{baseUrl?:string;apiKey?:string}){
    this.states[provider]=state;this.connections.set(this.connectionKey(provider,{baseUrl:request.baseUrl||providerDefaults[provider],apiKey:request.apiKey}),state);
  }
  async action(provider:Provider,action:'install'|'start'|'pull'){
    if(!providers.includes(provider))throw Error('지원하지 않는 제공자입니다.');
    if((action==='pull'||action==='start'&&provider==='vllm')&&!this.fields[provider].model.trim())throw Error('다운로드하거나 실행할 모델을 입력하세요.');
    return this.perform(action,provider);
  }
  private async perform(action:string,provider?:Provider,connections=this.fields){
    if(this.pending)throw Error('다른 모델 프로그램 작업이 진행 중입니다.');
    const connection=provider?{...this.fields[provider]}:null;
    const allConnections=Object.fromEntries(providers.map(name=>[name,{...connections[name]}])) as Record<Provider,ProviderConnection>;
    this.pending={id:crypto.randomUUID(),provider,action};this.feedback={message:action==='inspect_all'?'프로그램 상태 확인 중…':'처리 중…'};this.emit();
    try{
      if(action!=='inspect'&&action!=='inspect_all')await this.listen();
      const request=provider?{provider,...connection}:{connections:allConnections};
      const result=await this.host.run(this.pending.id,{action,...request});
      if(action==='inspect_all'){
        for(const state of result)this.record(state.provider,state,allConnections[state.provider as Provider]);
        this.feedback={message:''};
      }else if(action==='inspect'){
        this.record(provider!,result,connection!);this.feedback={message:''};
      }else{
        this.pending={...this.pending,id:crypto.randomUUID()};
        this.record(provider!,await this.host.run(this.pending.id,{action:'inspect',...request}),connection!);
        this.feedback={message:result.message||'완료했습니다.'};
      }
      return result;
    }catch(error){this.feedback={message:error instanceof Error?error.message:String(error),error:true};throw error;}
    finally{this.pending=null;this.emit();}
  }
}

let pickerSequence=0;
export type ConnectionPresentation={state:'connected'|'disconnected'|'checking'|'neutral';label:string};

// Keep the native select as the form/event contract, and render an accessible
// popup separately: native OS option menus cannot display per-row status bars.
function providerPicker(select:HTMLSelectElement,presentation:(value:string)=>ConnectionPresentation,onOpen:()=>void,onDisconnect:()=>void){
  const box=document.createElement('div');box.className='provider-select';
  const trigger=document.createElement('button');trigger.type='button';trigger.className='provider-select-trigger';
  trigger.innerHTML='<span class="provider-trigger-name"></span><small class="provider-trigger-status" role="status"></small><svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.6" aria-hidden="true"><path d="m6 8 4 4 4-4"/></svg>';
  const triggerText=trigger.querySelector('span')!,triggerStatus=trigger.querySelector('small')!;
  trigger.setAttribute('role','combobox');trigger.setAttribute('aria-haspopup','listbox');trigger.setAttribute('aria-expanded','false');
  const menu=document.createElement('div');menu.className='provider-select-menu';menu.id=`provider-options-${++pickerSequence}`;
  menu.hidden=true;menu.setAttribute('role','listbox');menu.setAttribute('aria-label','제공자');
  menu.innerHTML='<div class="provider-menu-heading" aria-hidden="true"><span>제공자</span><span>연결 상태</span></div>';
  trigger.setAttribute('aria-controls',menu.id);
  select.after(box);box.append(trigger);document.body.append(menu);select.hidden=true;
  let opened=false,active=0,disposed=false;
  // Keep focus on macOS WebKit: a second pointer press can otherwise blur the
  // focused button before click, closing the menu just before click reopens it.
  trigger.onpointerdown=event=>{if(event.button===0)event.preventDefault();};
  const choices=()=>Array.from(select.options).filter(option=>!option.disabled);
  function position(){
    if(!opened)return;
    const rect=trigger.getBoundingClientRect(),width=Math.min(Math.max(rect.width,280),window.innerWidth-24);
    menu.style.width=`${width}px`;menu.style.maxHeight=`${Math.min(410,window.innerHeight-24)}px`;
    const height=menu.offsetHeight,below=window.innerHeight-rect.bottom-12,above=rect.top-12;
    menu.style.left=`${Math.max(12,Math.min(rect.left,window.innerWidth-width-12))}px`;
    const down=below>=height||below>=above;
    menu.style.maxHeight=`${Math.max(100,Math.min(410,down?below:above))}px`;
    menu.style.top=`${down?rect.bottom+7:Math.max(12,rect.top-menu.offsetHeight-7)}px`;
  }
  function focusActive(){
    const rows=menu.querySelectorAll<HTMLElement>('[role=option]');
    rows.forEach((row,index)=>row.classList.toggle('is-active',index===active));
    const row=rows[active];if(row){trigger.setAttribute('aria-activedescendant',row.id);row.scrollIntoView({block:'nearest'});}
  }
  function render(){
    if(disposed)return;
    const selected=select.selectedOptions[0],status=presentation(select.value);
    trigger.disabled=select.disabled;trigger.dataset.connectionState=status.state;
    trigger.setAttribute('aria-label',`제공자: ${selected?.textContent||'선택'}`);
    trigger.title=`${selected?.textContent||'제공자'} · ${status.label}`;
    const name=selected?.textContent||'제공자 선택';
    if(triggerText.textContent!==name)triggerText.textContent=name;
    if(triggerStatus.textContent!==status.label)triggerStatus.textContent=status.label;
    if(opened){
      const options=choices(), existing=Array.from(menu.querySelectorAll<HTMLElement>('[role=option]'));
      if(existing.length!==options.length||options.some((option,index)=>option.value!==existing[index].dataset.providerValue)){
        existing.forEach(row=>row.remove());
        menu.insertAdjacentHTML('beforeend',options.map((option,index)=>
          `<div id="${menu.id}-${index}" role="option" data-provider-value="${escapeHtml(option.value)}" class="provider-menu-option"><span class="provider-menu-check" aria-hidden="true"></span><span class="provider-menu-name"></span><small></small></div>`).join(''));
      }
      menu.querySelectorAll<HTMLElement>('[role=option]').forEach((row,index)=>{
        const option=options[index], status=presentation(option.value), isSelected=option.value===select.value;
        row.setAttribute('aria-selected',String(isSelected));
        row.dataset.connectionState=status.state;
        row.classList.toggle('is-active',index===active);
        const [check,name,detail]=row.children;
        if(check.textContent!==(isSelected?'✓':''))check.textContent=isSelected?'✓':'';
        if(name.textContent!==option.textContent)name.textContent=option.textContent;
        if(detail.textContent!==status.label)detail.textContent=status.label;
      });
      position();
      const row=menu.querySelectorAll<HTMLElement>('[role=option]')[active];if(row)trigger.setAttribute('aria-activedescendant',row.id);
    }
  }
  function close(){opened=false;menu.hidden=true;trigger.setAttribute('aria-expanded','false');trigger.removeAttribute('aria-activedescendant');}
  function open(){
    if(trigger.disabled)return;
    trigger.focus();
    opened=true;active=Math.max(0,choices().findIndex(option=>option.value===select.value));
    menu.hidden=false;trigger.setAttribute('aria-expanded','true');render();focusActive();onOpen();
  }
  function choose(value:string){
    close();trigger.focus();if(select.value===value)return;
    select.value=value;select.dispatchEvent(new Event('change',{bubbles:true}));render();
  }
  // The picker lives inside a label for the hidden native select. Cancel label
  // activation so one pointer click cannot close and then reopen the popup.
  trigger.onclick=event=>{event.preventDefault();opened?close():open();};
  trigger.onkeydown=event=>{
    if(event.key==='Escape'){if(opened){event.preventDefault();event.stopPropagation();close();}return;}
    if(event.key==='Tab'){close();return;}
    if(['ArrowDown','ArrowUp','Home','End'].includes(event.key)){
      event.preventDefault();const wasOpen=opened;if(!opened)open();
      if(event.key==='Home')active=0;else if(event.key==='End')active=choices().length-1;
      else if(wasOpen)active=(active+(event.key==='ArrowDown'?1:-1)+choices().length)%choices().length;
      focusActive();return;
    }
    if(event.key==='Enter'||event.key===' '){event.preventDefault();if(opened){const option=choices()[active];if(option)choose(option.value);}else open();}
  };
  menu.onpointerdown=event=>event.preventDefault();
  menu.onclick=event=>{const row=(event.target as HTMLElement).closest<HTMLElement>('[data-provider-value]');if(row)choose(row.dataset.providerValue!);};
  const outside=(event:PointerEvent)=>{if(!box.contains(event.target as Node)&&!menu.contains(event.target as Node))close();};
  const blur=(event:FocusEvent)=>{if(!box.contains(event.relatedTarget as Node|null))close();};
  box.addEventListener('focusout',blur);document.addEventListener('pointerdown',outside);
  window.addEventListener('resize',position);document.addEventListener('scroll',position,true);
  const observer=new MutationObserver(()=>{if(!select.isConnected)onDisconnect();else render();});
  observer.observe(select,{attributes:true,childList:true,subtree:true});
  // The containing settings view is replaced when navigating; remove the portal
  // and global listeners then, even if no later provider event is emitted.
  const removal=new MutationObserver(()=>{if(!select.isConnected)onDisconnect();});
  removal.observe(document.body,{childList:true,subtree:true});
  function dispose(){
    if(disposed)return;disposed=true;close();observer.disconnect();removal.disconnect();menu.remove();box.remove();select.hidden=false;
    document.removeEventListener('pointerdown',outside);document.removeEventListener('scroll',position,true);window.removeEventListener('resize',position);
  }
  render();return {render,dispose,isOpen:()=>opened};
}

export function bindProviderInstall(select:HTMLSelectElement,controller:ProviderDownloads,options:{
  connection:()=>{baseUrl:string;apiKey?:string;model?:string};
  watch?:HTMLElement[];
  onChanged?:()=>Promise<unknown>|void;
  liveStatus?: boolean;
  externalStatus?:(value:string)=>ConnectionPresentation|undefined;
}){
  const label=select.closest('label');if(!label)throw Error('제공자 선택란의 label이 없습니다.');
  const wrapper=document.createElement('div');wrapper.className='provider-choice';
  label.before(wrapper);wrapper.append(label);
  const controls=document.createElement('span');controls.className='provider-choice-actions';wrapper.append(controls);
  const feedback=document.createElement('div');feedback.className='provider-choice-feedback';feedback.setAttribute('role','status');wrapper.append(feedback);
  const feedbackText=document.createElement('span'),progressBar=document.createElement('progress'),cancel=document.createElement('button');
  cancel.type='button';cancel.className='ghost';cancel.textContent='취소';cancel.dataset.providerCancel='';
  feedback.append(feedbackText,progressBar,cancel);
  const originalTitle=select.title;
  const selectedProvider=()=>options.liveStatus?managedProvider(select.value,options.connection().baseUrl):localProvider(select.value);
  let dirty=true,checking=false,checkingAll=false,wantAll=false,working=false,disposed=false,message='',failed=false;
  function presentation(value:string):ConnectionPresentation{
    const selected=value===select.value;
    const provider=selected?selectedProvider():localProvider(value);
    if(!provider)return options.externalStatus?.(value) ?? {state:'neutral',label:value==='openai-codex'?'계정 인증':value==='mlx'?'앱 관리 모델':'API 키 연결'};
    const connection=selected?options.connection():{baseUrl:providerDefaults[provider],apiKey:''};
    const state=controller.connectionState(provider,connection);
    if(!state)return {state: selected&&failed ? 'disconnected' : 'checking',label: selected&&failed ? '확인 실패' : '확인 중'};
    return {state:state.running?'connected':'disconnected',label:state.running?'연결됨':state.installed||state.error?.includes('HTTP')?'연결 안 됨':'미설치'};
  }
  const picker=providerPicker(select,presentation,()=>{wantAll=true;render();},()=>dispose());
  function sync(){
    const provider=selectedProvider();if(!provider)return null;
    const connection=options.connection();
    Object.assign(controller.fields[provider],{baseUrl:connection.baseUrl||providerDefaults[provider],apiKey:connection.apiKey||'',model:connection.model||''});
    return provider;
  }
  function refreshModelsOnReconnect(provider:Provider,connection:ReturnType<typeof options.connection>,before?:ProviderState){
    if(!options.liveStatus||before?.running!==false||!controller.connectionState(provider,connection)?.running||
      !select.isConnected||provider!==selectedProvider())return;
    const current=options.connection();
    if(connection.baseUrl===current.baseUrl&&connection.apiKey===current.apiKey)void options.onChanged?.();
  }
  async function inspect(){
    if(checking||disposed)return;
    if(controller.pending){dirty=true;return;}
    const provider=sync();dirty=false;if(!provider){render();return;}
    const connection=options.connection();
    const before=controller.connectionState(provider,connection);
    checking=true;render();
    try{
      await controller.inspect(provider);
      if(failed){message='';failed=false;}
      refreshModelsOnReconnect(provider,connection,before);
    }catch(error){message=error instanceof Error?error.message:String(error);failed=true;}
    finally{checking=false;render();}
  }
  async function inspectAll(){
    if(disposed||checkingAll)return;
    if(controller.pending){wantAll=true;return;}
    wantAll=false;checkingAll=true;sync();dirty=false;
    const connections=Object.fromEntries(providers.map(provider=>[provider,{baseUrl:providerDefaults[provider],apiKey:'',model:''}])) as Record<Provider,ProviderConnection>;
    const selected=selectedProvider(), connection=options.connection();
    if(selected)connections[selected]={...connections[selected],...connection,apiKey:connection.apiKey||''};
    const before=selected?controller.connectionState(selected,connection):undefined;
    try{
      await controller.refresh(connections);
      if(failed){message='';failed=false;}
      if(selected)refreshModelsOnReconnect(selected,connection,before);
    }catch(error){message=String(error);failed=true;}
    finally{checkingAll=false;render();}
  }
  function render(){
    if(!select.isConnected){dispose();return;}
    const provider=selectedProvider(),state=provider?controller.connectionState(provider,options.connection()):undefined;
    const enabled=!!provider;
    select.classList.toggle('provider-connection-bar',enabled);
    const status=presentation(select.value).state;
    if(enabled){
      select.dataset.connectionState=status;
      select.title=`${providerNames[provider!]} · ${status==='checking'?'연결 확인 중':status==='connected'?'연결됨':'연결 안 됨'}${state?.installed?' · 설치됨':state?' · 미설치':''}`;
      select.setAttribute('aria-description',select.title);
    }else{delete select.dataset.connectionState;select.title=originalTitle;select.removeAttribute('aria-description');}
    const display=providerPresentation(state),busy=!!controller.pending;
    const action=display.install?'install':display.start?'start':null;
    controls.hidden=!enabled||!action;
    const actionKey=enabled&&action?`${provider}:${action}`:'';
    if(controls.dataset.actionKey!==actionKey){
      controls.dataset.actionKey=actionKey;
      controls.innerHTML=actionKey?`<button type="button" class="ghost" data-provider-action aria-label="${escapeHtml(providerNames[provider!])} ${action==='install'?'다운로드':'서버 실행'}" title="${action==='install'?'프로그램 다운로드·설치':'모델 서버 실행'}">${action==='install'?'↓ 다운로드':'⏻'}</button>`:'';
      controls.querySelector<HTMLButtonElement>('button')?.addEventListener('click',async()=>{
        const selected=sync();if(!selected||!action)return;working=true;message='';failed=false;render();
        try{const result=await controller.action(selected,action);message=result.message||'완료했습니다.';if(select.isConnected)await options.onChanged?.();}
        catch(error){message=error instanceof Error?error.message:String(error);failed=true;}
        finally{working=false;render();}
      });
    }
    const actionButton=controls.querySelector<HTMLButtonElement>('button');if(actionButton)actionButton.disabled=busy;
    const active=working||controller.pending?.provider===provider&&!['inspect','inspect_all'].includes(controller.pending.action);
    const progress=active?controller.feedback:null;
    const unavailable=state&&!state.installed&&!state.installation.available?state.installation.message:'';
    feedback.hidden=!enabled||!message&&!progress?.message&&!unavailable;
    feedback.classList.toggle('error',active?!!progress?.error:failed);
    feedbackText.textContent=progress?.message||message||unavailable;progressBar.hidden=!active;cancel.hidden=!active;
    if(progress?.total){progressBar.max=progress.total;progressBar.value=progress.bytes||0;}else progressBar.removeAttribute('value');
    picker.render();
    if(!busy&&wantAll&&!checkingAll){wantAll=false;queueMicrotask(()=>void inspectAll());}
    else if(!busy&&dirty&&!checking&&!checkingAll){dirty=false;queueMicrotask(()=>void inspect());}
  }
  function changed(){dirty=true;message='';failed=false;render();}
  const unsubscribe=controller.subscribe(render);
  cancel.onclick=()=>void controller.cancel().catch(error=>{message=String(error);failed=true;render();});
  const watched=[select,...(options.watch||[])];for(const node of watched)node.addEventListener('change',changed);
  function refreshLive(){
    if(disposed||document.hidden||!wrapper.getClientRects().length)return;
    if(picker.isOpen())wantAll=true;
    else if(selectedProvider())dirty=true;
    render();
  }
  const liveTimer=options.liveStatus?window.setInterval(refreshLive,4000):undefined;
  if(options.liveStatus)window.addEventListener('focus',refreshLive);
  select.addEventListener('provider-status',render);
  select.addEventListener('provider-refresh',refreshLive);
  function dispose(){if(disposed)return;disposed=true;window.clearInterval(liveTimer);window.removeEventListener('focus',refreshLive);select.removeEventListener('provider-status',render);select.removeEventListener('provider-refresh',refreshLive);unsubscribe();picker.dispose();for(const node of watched)node.removeEventListener('change',changed);}
  render();
  return dispose;
}

