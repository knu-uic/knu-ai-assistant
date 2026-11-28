/** Group curriculum documents for list presentation before paginating groups. */
export type AcademicGroup={key:string;sourceCode:string;title:string;curriculum:boolean;items:any[]};
const h=(v:unknown)=>String(v??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]!));

export function groupAcademicItems(items:any[]):AcademicGroup[]{
  const groups:AcademicGroup[]=[],bySource=new Map<string,AcademicGroup>();
  for(const item of items){
    const code=String(item.source_code||''),curriculum=code.endsWith('_curriculum');
    if(curriculum){
      let group=bySource.get(code);
      if(!group){group={key:'curriculum:'+code,sourceCode:code,title:item.source||code,curriculum:true,items:[]};groups.push(group);bySource.set(code,group);}
      group.items.push(item);
    }else groups.push({key:'document:'+(item.id||item.url),sourceCode:code,title:item.title,curriculum:false,items:[item]});
  }
  return groups;
}

export async function loadAcademicPage(api:(path:string)=>Promise<any>,params:URLSearchParams,page:number,pageSize:number){
  const query=new URLSearchParams(params);query.set('limit','100');query.set('offset','0');
  const first=await api(`/notices/feed?${query}`);const items=[...first.items];let offset=first.items.length;
  // Fetch complete academic groups: a group's years must not split across pages.
  while(offset<first.total){
    query.set('offset',String(offset));const next=await api(`/notices/feed?${query}`);
    if(!next.items.length)break;
    items.push(...next.items);offset+=next.items.length;
  }
  const unique=[...new Map(items.map(item=>[item.kind+':'+(item.id||item.url),item])).values()];
  const groups=groupAcademicItems(unique);const selectedPage=Math.min(Math.max(1,page),Math.max(1,Math.ceil(groups.length/pageSize)));
  const selected=groups.slice((selectedPage-1)*pageSize,selectedPage*pageSize);
  return {total:groups.length,stored_total:unique.filter(i=>i.kind==='stored').length,groups:selected,items:selected.flatMap(g=>g.items),page:selectedPage};
}

export function academicGroupMarkup(group:AcademicGroup,stored:(item:any)=>string,registry:(item:any)=>string){
  const saved=group.items.filter(i=>i.kind==='stored');
  if(!group.curriculum)return group.items.map(item=>item.kind==='stored'?stored(item):registry(item)).join('');
  if(!saved.length){const source=group.items.find(item=>!/[?&]year=/.test(item.url))||group.items[0];return registry({...source,title:group.title,collection_scope:'source'});}
  const representative=saved[0];
  // Use the exact notice row, including its metadata and action buttons.
  return stored({...representative,title:group.title,storage_bytes:saved.reduce((sum,item)=>sum+Number(item.storage_bytes||0),0)})
    .replaceAll(`data-notice="${representative.id}"`,`data-academic-detail="${h(group.sourceCode)}" data-academic-title="${h(group.title)}"`)
    .replaceAll(`data-notice-delete="${representative.id}"`,`data-academic-delete="${h(group.sourceCode)}"`);

}

export type CurriculumDetail={sourceCode:string;title:string;documents:any[];originals:any[]};
export function curriculumYearLabel(item:any,title:string):string{
  const text=String(item.title||'');
  return text.startsWith(title)?text.slice(title.length).trim().replace(/^\((.*)\)$/,'$1'):text;
}
export async function loadCurriculumDetail(api:(path:string)=>Promise<any>,sourceCode:string,title:string):Promise<CurriculumDetail>{
  const feed=await loadAcademicPage(api,new URLSearchParams({source_kind:'academic',source_code:sourceCode}),1,1);
  const rows=feed.items.filter((item:any)=>item.kind==='stored');
  // Sort by the first year in the intake label, not the publication/collection date.
  rows.sort((a:any,b:any)=>Number(curriculumYearLabel(b,title).match(/\d{4}/)?.[0]||0)-Number(curriculumYearLabel(a,title).match(/\d{4}/)?.[0]||0));
  const documents=await Promise.all(rows.map((item:any)=>api(`/notices/${item.id}`)));
  const originals=[...new Map(documents.flatMap((item:any)=>item.assets||[]).filter((asset:any)=>asset.kind==='attachment_pdf'&&asset.source_url).map((asset:any)=>[asset.source_url,asset])).values()];
  return {sourceCode,title,documents,originals};
}
export function curriculumDetailMarkup(detail:CurriculumDetail,id:number):string{
  return `<section class="curriculum-detail-controls"><div class="curriculum-source-actions">${detail.originals.map(asset=>`<button class="ghost" data-external-url="${h(asset.source_url)}">원본 PDF 열기 · ${h(asset.filename||'PDF')}</button>`).join('')}<button class="ghost" id="refresh-curriculum">전체 수집·갱신</button></div><label>적용 학년도<select id="curriculum-year">${detail.documents.map(item=>`<option value="${item.id}" ${item.id===id?'selected':''}>${h(curriculumYearLabel(item,detail.title))}</option>`).join('')}</select></label><p class="muted">아래 내용의 수정·삭제는 선택한 학년도 문서에 적용됩니다.</p></section>`;
}
export function bindAcademicDetails(root:ParentNode,open:(sourceCode:string,title:string)=>void){
  root.querySelectorAll<HTMLElement>('[data-academic-detail]').forEach(button=>button.onclick=()=>open(button.dataset.academicDetail!,button.dataset.academicTitle!));
}
export function bindCurriculumYear(root:ParentNode,select:(id:number)=>void){
  const picker=root.querySelector<HTMLSelectElement>('#curriculum-year');
  if(picker)picker.onchange=()=>select(Number(picker.value));
}

export function bindAcademicDeletes(root:ParentNode,options:{confirm:(title:string)=>Promise<boolean>;remove:(code:string)=>Promise<unknown>;changed:()=>Promise<void>;error:(error:unknown)=>void}){
  root.querySelectorAll<HTMLButtonElement>('[data-academic-delete]').forEach(button=>button.onclick=async()=>{
    if(button.disabled)return;button.disabled=true;
    try{if(!await options.confirm(button.dataset.noticeTitle||''))return;await options.remove(button.dataset.academicDelete!);await options.changed();}
    catch(error){options.error(error);}finally{button.disabled=false;}
  });
}
