type Api=(path:string,init?:RequestInit)=>Promise<any>;
const h=(v:unknown)=>String(v??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]!));
const running=(s:any)=>['queued','running'].includes(s?.status);
const labels:Record<string,string>={queued:'준비 중',running:'동기화 중',complete:'동기화 완료',partial:'일부 소스 실패',failed:'동기화 실패',interrupted:'동기화 중단'};
export function mountListSync(options:{container:HTMLElement;button:HTMLButtonElement;sourceKind:'notice'|'academic';getSources:()=>string[]|null;api:Api;onProgress:()=>unknown;onError:(message:string)=>void}){
  const {container,button,sourceKind,getSources,api,onProgress,onError}=options;
  const panel=document.createElement('section');panel.className='list-sync-progress';panel.setAttribute('aria-label','목록 동기화 진행');
  container.querySelector('.notice-primary-filters')?.after(panel);
  const view=document.createElement('button');view.className='ghost';view.type='button';view.hidden=true;button.after(view);
  let state:any={status:'idle',sources:[]},supported:any[]|null=null,timer:number|undefined,disposed=false,requesting=false,sequence=0;
  const name=sourceKind==='notice'?'공지':'대학생활';
  const uiStates=new Map<string,any>();
  const uiKey=()=>`knu-list-sync-view:${sourceKind}:${state.id}`;
  const readUi=()=>{if(uiStates.has(uiKey()))return {...uiStates.get(uiKey())};try{return JSON.parse(localStorage.getItem(uiKey())||'{}')||{}}catch{return {}}};
  const saveUi=(value:any)=>{uiStates.set(uiKey(),{...value});try{localStorage.setItem(uiKey(),JSON.stringify(value))}catch{/* Display remains functional without local storage. */}};
  const render=()=>{
    const codes=getSources();
    const selected=codes===null?supported?.filter(s=>s.source_kind===sourceKind):supported?.filter(s=>codes.includes(s.code)&&s.source_kind===sourceKind);
    const unsupported=codes!==null&&Boolean(supported&&(codes.length===0||selected?.length!==codes.length));
    const scopeName=codes===null?'전체 '+name+' 소스':selected?.length===1?selected[0].name:`선택한 ${codes.length}개 ${name} 소스`;

    button.disabled=requesting||running(state)||supported===null||unsupported;
    button.textContent=running(state)?`${state.source_kind==='academic'?'대학생활':'공지'} 목록 동기화 중…`:unsupported?'목록 동기화 미지원':`${name} 목록 동기화`;
    button.title=unsupported?'이 자료는 수집 소스로 등록되어 있지 않습니다. 전체 또는 다른 소스를 선택하세요.':`${scopeName} 목록 동기화`;
    const relevant=state.status!=='idle'&&(running(state)||state.source_kind===sourceKind);
    const ui=readUi();
    if(relevant&&!running(state)&&!ui.terminalSeen){ui.collapsed=state.status==='complete';ui.terminalSeen=true;saveUi(ui)}
    panel.hidden=!relevant||Boolean(ui.dismissed);
    view.hidden=!relevant||!ui.dismissed;
    view.textContent=running(state)?'동기화 진행 보기':'최근 동기화 결과';
    if(panel.hidden)return;
    const elapsed=Math.max(0,Math.floor(((state.finished_at?Date.parse(state.finished_at):Date.now())-Date.parse(state.started_at))/1000));
    const pages=state.pages_total==null?`${state.pages_completed||0}페이지 완료 · ${running(state)?'전체 페이지 확인 중':'일부 소스의 전체 페이지 미확인'}`:`${state.pages_completed||0} / ${state.pages_total}페이지`;
    const count=(n:any)=>Number(n||0).toLocaleString();
    panel.innerHTML=`<div class="list-sync-head"><strong>${h(state.source_kind==='academic'?'대학생활':'공지')} ${h(labels[state.status]||state.status)}</strong><span>${Number.isFinite(elapsed)?elapsed:0}초 경과</span><div class="list-sync-actions"><button type="button" data-sync-collapse aria-expanded="${!ui.collapsed}">${ui.collapsed?'펼치기':'축소'}</button><button type="button" data-sync-dismiss title="진행 표시만 닫습니다. 실행 중인 동기화는 계속됩니다.">닫기</button></div></div>
      <p>소스 ${count(state.sources_completed)} / ${count(state.sources_total)}개 · ${h(pages)} · 목록 ${count(state.notices)}건 확인 · 신규 ${count(state.new)}건${state.pages_skipped?` · 기존 목록 ${count(state.pages_skipped)}페이지 생략`:""}</p>
      ${!ui.collapsed&&running(state)?`<progress ${state.pages_total?`value="${(Number(state.pages_completed||0)+Number(state.pages_skipped||0))}" max="${Number(state.pages_total)}"`:''} aria-label="목록 페이지 수집 진행"></progress>`:''}
      ${!ui.collapsed?(state.sources||[]).map((s:any)=>`<div class="list-sync-source"><span>${h(s.name)}</span><span>${h(({pending:'대기',detecting:'전체 페이지 확인 중',running:'수집 중',complete:'완료',failed:'실패'} as Record<string,string>)[s.status]||s.status)} · ${count(s.pages_completed)}${s.pages_total!=null?' / '+count(s.pages_total):''}페이지 · ${count(s.notices)}건${s.pages_skipped?' · '+count(s.pages_skipped)+'페이지 생략':''}${s.error?' · '+h(s.error):''}</span></div>`).join(''):''}
      ${state.error?`<p class="error">${h(state.error)}</p>`:''}`;
    panel.querySelector<HTMLButtonElement>('[data-sync-collapse]')!.onclick=()=>{ui.collapsed=!ui.collapsed;saveUi(ui);render()};
    panel.querySelector<HTMLButtonElement>('[data-sync-dismiss]')!.onclick=()=>{ui.dismissed=true;saveUi(ui);render()};
  };
  const dispose=()=>{disposed=true;window.clearTimeout(timer);document.removeEventListener('visibilitychange',visible)};
  const schedule=()=>{window.clearTimeout(timer);if(!disposed)timer=window.setTimeout(()=>void refresh(),running(state)?1500:6000)};
  const refresh=async()=>{
    if(disposed||!container.isConnected){dispose();return}
    if(document.hidden){schedule();return}
    try{
      const ticket=++sequence;
      const next=await api('/notices/sync-list');if(ticket!==sequence)return;if(disposed||!container.isConnected){dispose();return}
      const changed=state.id===next.id&&(state.notices!==next.notices||state.status!==next.status);
      state=next;supported=next.supported_sources||supported||[];render();if(changed)onProgress();
    }catch(error){button.disabled=true;panel.hidden=false;panel.textContent='목록 동기화 상태를 불러오지 못했습니다. '+String(error)}
    schedule();
  };
  function visible(){if(!document.hidden)void refresh()}
  document.addEventListener('visibilitychange',visible);
  button.onclick=async()=>{
    requesting=true;sequence+=1;render();
    try{
      const next=await api('/notices/sync-list',{method:'POST',body:JSON.stringify({source_kind:sourceKind,source_codes:getSources()||[],force_full:false})});
      if(!disposed&&container.isConnected){state=next;render();await refresh()}
    }catch(error){onError(String(error))}finally{requesting=false;if(!disposed)render()}
  };
  view.onclick=()=>{const ui=readUi();ui.dismissed=false;ui.collapsed=false;saveUi(ui);render()};
  render();void refresh();
  return {updateScope:render,dispose};
}
