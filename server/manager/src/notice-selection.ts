/** A selection can contain saved documents and registered, uncollected URLs. */
export type NoticeSelectionItem={id?:number|null;kind?:string;title:string;url?:string;source_code?:string;collectable?:boolean;collection_scope?:string};
const h=(v:unknown)=>String(v??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]!));
const stored=(item:NoticeSelectionItem)=>typeof item.id==='number'&&item.kind!=='registry';
const downloadable=(item:NoticeSelectionItem)=>!stored(item)&&item.kind==='registry'&&!!item.url&&!!item.source_code&&item.collectable!==false&&item.collection_scope!=='source';
const key=(item:NoticeSelectionItem)=>stored(item)?String(item.id):'url:'+item.url;

export function mountNoticeSelection(root:HTMLElement,options:{
 confirm:(title:string,message:string,label:string)=>Promise<boolean>;
 remove:(id:number)=>Promise<unknown>;
 collect:(items:{url:string;source_code:string}[])=>Promise<{accepted_count?:number;already_stored_urls?:string[];already_queued_urls?:string[]}>;
 refresh:()=>Promise<void>;notify:(message:string,error?:boolean)=>void;
}){
 const selected=new Map<string,NoticeSelectionItem>();let page:NoticeSelectionItem[]=[],scope:string|null=null,busy=false,active=false;
 const heading=root.querySelector<HTMLElement>('.notice-list-heading')!;
 const title=heading.querySelector('h3')!,count=heading.querySelector('#notice-count')!;
 const label=document.createElement('div');label.className='notice-list-label';
 label.innerHTML='<label class="notice-select-all"><input type="checkbox" aria-label="이 페이지의 공지 전체 선택"></label>';
 label.append(title,count);heading.replaceChildren(label);
 const actions=document.createElement('div');actions.className='notice-selection-actions';
 actions.innerHTML='<span class="notice-selected-count" aria-live="polite"></span><button type="button" class="ghost" data-clear-selection hidden>선택 해제</button><button type="button" class="ghost" data-download-selection disabled>선택 다운로드</button><button type="button" class="danger" data-delete-selection disabled>선택 삭제</button><button type="button" class="ghost" data-exit-selection>선택 완료</button>';
 heading.append(actions);
 const all=label.querySelector<HTMLInputElement>('input')!;
 const clear=actions.querySelector<HTMLButtonElement>('[data-clear-selection]')!;
 const remove=actions.querySelector<HTMLButtonElement>('[data-delete-selection]')!;
 const download=actions.querySelector<HTMLButtonElement>('[data-download-selection]')!;
 const counter=actions.querySelector<HTMLElement>('.notice-selected-count')!;
 const exit=actions.querySelector<HTMLButtonElement>('[data-exit-selection]')!;
 const menu=document.createElement('div');menu.className='notice-context-menu';menu.popover='manual';menu.setAttribute('role','menu');
 menu.innerHTML='<button type="button" role="menuitem">선택 모드</button>';root.append(menu);
 const menuAction=menu.querySelector<HTMLButtonElement>('button')!;
 let menuEvents:AbortController|null=null;
 const closeMenu=()=>{menu.hidePopover();menuEvents?.abort();menuEvents=null;};
 const watchRoot=new MutationObserver(()=>{if(!root.isConnected){closeMenu();watchRoot.disconnect();}});
 watchRoot.observe(document.body,{childList:true,subtree:true});
 root.addEventListener('contextmenu',event=>{
  if(!(event.target instanceof Element)||!event.target.closest('#notice-list,.notice-list-heading')||busy)return;
  event.preventDefault();menuAction.textContent=active?'선택 모드 종료':'선택 모드';
  menu.style.left=`${Math.max(4,Math.min(event.clientX,window.innerWidth-160))}px`;
  menu.style.top=`${Math.max(4,Math.min(event.clientY,window.innerHeight-52))}px`;
  menuEvents?.abort();menuEvents=new AbortController();
  document.addEventListener('pointerdown',event=>{if(!menu.contains(event.target as Node))closeMenu();},{signal:menuEvents.signal});
  document.addEventListener('keydown',event=>{if(event.key==='Escape'){event.preventDefault();closeMenu();}},{signal:menuEvents.signal});
  menu.showPopover();menuAction.focus();
 });
 const sync=()=>{
  root.classList.toggle('notice-selection-mode',active);exit.disabled=busy;
  const onPage=page.filter(item=>selected.has(key(item))).length;
  const saved=[...selected.values()].filter(stored).length,pending=[...selected.values()].filter(downloadable).length;
  all.title=page.length?'현재 페이지의 공지 전체 선택':'이 페이지에는 선택할 공지가 없습니다.';
  all.checked=page.length>0&&onPage===page.length;all.indeterminate=onPage>0&&onPage<page.length;all.disabled=busy||!page.length;
  counter.textContent=selected.size?`${selected.size}개 선택`:'';
  clear.hidden=!selected.size;clear.disabled=busy;remove.disabled=busy||!saved;download.disabled=busy||!pending;
  remove.title=`선택한 저장 공지 ${saved}건 삭제`;download.title=`선택한 미수집 공지 ${pending}건 다운로드`;
  root.querySelectorAll<HTMLInputElement>('[data-notice-select]').forEach(input=>{input.checked=selected.has(input.dataset.noticeSelect!);input.disabled=busy;input.closest('article')?.classList.toggle('selected-notice',input.checked);});
 };
 const finish=()=>{if(busy)return;active=false;selected.clear();sync();};
 exit.onclick=finish;
 menuAction.onclick=()=>{closeMenu();if(active)finish();else{active=true;sync();all.focus();}};
 all.onchange=()=>{for(const item of page){if(all.checked)selected.set(key(item),item);else selected.delete(key(item));}sync();};
 clear.onclick=()=>{selected.clear();sync();};
 download.onclick=async()=>{
  if(busy)return;const entries=[...selected.values()].filter(downloadable);if(!entries.length)return;
  busy=true;download.textContent='다운로드 요청 중…';sync();let accepted=false;
  try{
   const result=await options.collect(entries.map(item=>({url:item.url!,source_code:item.source_code!})));
   accepted=true;
   for(const item of entries)selected.delete(key(item));
   const count=result.accepted_count??entries.length,skipped=result.already_stored_urls?.length||0;
   const queued=result.already_queued_urls?.length||0;
   options.notify(`${count}건을 다운로드 대기열에 추가했습니다.${queued?` 이미 대기 중이거나 처리 중인 공지 ${queued}건.`:''}${skipped?` 이미 저장된 ${skipped}건은 건너뛰었습니다.`:''}`);
   if(root.isConnected)await options.refresh();
  }catch(error){options.notify(`${accepted?'다운로드 요청은 접수됐지만 목록을 갱신하지 못했습니다':'선택 다운로드 실패'}: ${String(error)}`,true);}
  finally{busy=false;download.textContent='선택 다운로드';sync();}
 };
 remove.onclick=async()=>{
  if(busy)return;const entries=[...selected.values()].filter(stored);if(!entries.length)return;
  const titles=entries.slice(0,6).map(item=>`• ${item.title}`).join('\n');
  const pending=selected.size-entries.length;
  if(!await options.confirm('선택한 공지 삭제',`${entries.length}건의 저장 데이터(본문·첨부·임베딩·수정 이력)를 삭제합니다. 목록과 원문 링크는 남습니다.${pending?` 미수집 공지 ${pending}건은 유지합니다.`:''}\n\n${titles}${entries.length>6?`\n외 ${entries.length-6}건`:''}`,'선택 삭제'))return;
  busy=true;sync();let deleted=0;const failures:string[]=[];
  try{
   for(let index=0;index<entries.length;index++){
    remove.textContent=`삭제 중 ${index+1}/${entries.length}`;
    const item=entries[index];
    try{await options.remove(item.id!);selected.delete(key(item));deleted++;}
    catch(error){failures.push(`${item.title}: ${String(error)}`);}
   }
   if(deleted&&root.isConnected)await options.refresh();
   if(failures.length)options.notify(`${deleted}건 삭제, ${failures.length}건 실패. 실패한 공지는 선택을 유지했습니다. ${failures[0]}`,true);
   else options.notify(`선택한 공지 ${deleted}건의 저장 데이터를 삭제했습니다.`);
  }catch(error){options.notify(`삭제 결과를 새로고침하지 못했습니다. ${String(error)}`,true);}
  finally{busy=false;remove.textContent='선택 삭제';sync();}
 };
 sync();
 return {
  checkbox:(item:NoticeSelectionItem)=>stored(item)||downloadable(item)?`<label class="notice-select"><input type="checkbox" data-notice-select="${h(key(item))}" aria-label="${h(item.title)} 선택" ${selected.has(key(item))?'checked':''} ${busy?'disabled':''}></label>`:'',
  setScope:(value:string)=>{if(scope!==null&&scope!==value&&!busy){selected.clear();sync();}scope=value;},
  setPage:(items:NoticeSelectionItem[])=>{page=items.filter(item=>stored(item)||downloadable(item));sync();},
  bind:()=>{root.querySelectorAll<HTMLInputElement>('[data-notice-select]').forEach(input=>{input.onchange=()=>{const id=input.dataset.noticeSelect!,item=page.find(value=>key(value)===id);if(!item)return;if(input.checked)selected.set(id,item);else selected.delete(id);sync();};});sync();},
 };
}
