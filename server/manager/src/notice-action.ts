/** The checkmark is reserved for rows actually stored in the database. */
export type CollectionState = 'download' | 'waiting' | 'busy' | 'retry' | 'saved';
export function collectionState(stored:boolean, status:string, runStatus:string, active:boolean):CollectionState {
  if(stored)return 'saved';
  if(status==='failed')return 'retry';
  if(['stopped','interrupted','dismissed','failed'].includes(runStatus))return 'retry';
  if(['pending','processing','collecting','collected','ready','refining'].includes(status)
    && (active || runStatus==='waiting_documents'))return 'busy';
  return 'download';
}
export const COLLECTION_STEPS = ['본문·첨부 수집','정제','임베딩 생성','DB 저장'];
export function collectionStep(status='', stage=''):number {
  if(status==='complete'||status==='skipped')return 4;
  if(status==='refining') {
    if(stage.includes('DB 저장'))return 3;
    if(stage.includes('임베딩'))return 2;
    return 1;
  }
  if(['ready','collected'].includes(status))return 1;
  return 0;
}
function stepRing(step:number):string {
  const arc=(index:number)=>{
    const start=(-90+index*90+7)*Math.PI/180,end=(-90+(index+1)*90-7)*Math.PI/180;
    return `M ${12+9*Math.cos(start)} ${12+9*Math.sin(start)} A 9 9 0 0 1 ${12+9*Math.cos(end)} ${12+9*Math.sin(end)}`;
  };
  return COLLECTION_STEPS.map((_,index)=>`<path class="notice-step ${index<step?'done':index===step?'active':'pending'}" d="${arc(index)}"/>${index===step?`<path class="notice-step-shine" d="${arc(index)}" pathLength="100"/>`:''}`).join('')+`<text x="12" y="12.5" class="notice-step-number">${Math.min(step+1,4)}</text>`;
}
export function noticeAction(state:CollectionState, label='', step=0):string {
  step=Math.max(0,Math.min(3,step));
  const title=label || (state==='saved'?'저장된 공지 열기':state==='waiting'?'수집 대기':state==='busy'?`${COLLECTION_STEPS[step]} · ${step+1}/4단계`:state==='retry'?'수집 다시 시도':'공지 수집');
  const path=state==='saved'?'<path d="m5 12 4 4L19 6"/>':state==='waiting'?'<circle cx="12" cy="12" r="8"/><path d="M12 7v5l3 2"/>':state==='busy'?stepRing(step):state==='retry'?'<path d="M20 7v5h-5M20 12a8 8 0 1 0-2 6"/>':'<path d="M12 3v12m-5-5 5 5 5-5M4 17v4h16v-4"/>';
  const safe=title.replaceAll('&','&amp;').replaceAll('"','&quot;').replaceAll('<','&lt;').replaceAll('>','&gt;');
  const progress=state==='busy'?`role="progressbar" aria-label="${safe}" aria-valuemin="0" aria-valuemax="4" aria-valuenow="${step}" aria-valuetext="${COLLECTION_STEPS[step]} · ${step+1}/4단계"`:'';
  const disabled=state==='busy'?'disabled aria-busy="true"':state==='waiting'?'disabled':'';
  return `<button type="button" class="notice-collect-icon ${state}" aria-label="${safe}" title="${safe}" ${disabled}><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" ${state==='busy'?progress:'aria-hidden="true"'}>${path}</svg></button>`;
}
export function noticeTitle(title:string,url:string):string {
  const escape=(v:string)=>v.replaceAll('&','&amp;').replaceAll('"','&quot;').replaceAll('<','&lt;').replaceAll('>','&gt;');
  return `<button type="button" class="text-link notice-original-title" data-notice-original="${escape(url)}" title="학교 게시판 원문 열기"><strong>${escape(title)}</strong></button>`;
}
export function bindNoticeOriginals(root:ParentNode, open:(url:string)=>void) {
  root.querySelectorAll<HTMLButtonElement>('[data-notice-original]').forEach(button=>button.onclick=()=>open(button.dataset.noticeOriginal!));
}

export function noticeDeleteButton(id:number,title:string,icon=false):string {
  const safe=title.replaceAll('&','&amp;').replaceAll('"','&quot;').replaceAll('<','&lt;').replaceAll('>','&gt;');
  const glyph='<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M3 6h18M9 6V3h6v3M5 6l1 15h12l1-15M10 10v7M14 10v7"/></svg>';
  return `<button type="button" class="${icon?'notice-collect-icon notice-delete-icon':'danger'}" data-notice-delete="${id}" data-notice-title="${safe}" aria-label="저장 데이터 삭제" title="저장 데이터 삭제">${icon?glyph:'저장 데이터 삭제'}</button>`;
}

export function storedNoticeActions(id:number,title:string):string {
  return `<div class="stored-notice-actions">${noticeDeleteButton(id,title,true)}<span data-notice="${id}">${noticeAction('saved')}</span></div>`;
}

export function bindNoticeDeletes(root:ParentNode,options:{confirm:(title:string)=>Promise<boolean>;remove:(id:number)=>Promise<unknown>;changed:()=>Promise<void>;error:(error:unknown)=>void}) {
  root.querySelectorAll<HTMLButtonElement>('[data-notice-delete]').forEach(button=>button.onclick=async()=>{
    if(button.disabled)return;
    button.disabled=true;
    try {
      if(!await options.confirm(button.dataset.noticeTitle||''))return;
      await options.remove(Number(button.dataset.noticeDelete));
      await options.changed();
    } catch(error) { options.error(error); }
    finally { button.disabled=false; }
  });
}

export function bindNoticeDownloads(root:ParentNode, options:{pending:Set<string>; changed:()=>void; collect:(url:string,source:string,scope?:string)=>Promise<void>; error:(error:unknown)=>void}) {
  root.querySelectorAll<HTMLElement>('[data-collect-url]').forEach(holder=>{
    const button=holder.querySelector<HTMLButtonElement>('button');
    if(!button)return;
    button.onclick=async()=>{
      const url=holder.dataset.collectUrl!;
      if(options.pending.has(url))return;
      options.pending.add(url);options.changed();
      try { await options.collect(url,holder.dataset.collectSource!,holder.dataset.collectScope); }
      catch(error) { options.error(error); }
      finally { options.pending.delete(url);options.changed(); }
    };
  });
}
