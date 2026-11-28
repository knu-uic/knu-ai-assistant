import './notice-card-filters.css';

export type NoticeCardState={scopes:string[];departments:string[];categories:string[]};
type Source={code:string;name:string;department?:string|null;notice_scope?:string};
const h=(value:unknown)=>String(value??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]!));

export function toggleCardSelection(values:string[],value:string,choices:string[]):string[]{
  if(!value)return [];
  const selected=new Set(values);
  if(selected.has(value))selected.delete(value);else selected.add(value);
  const next=choices.filter(choice=>selected.has(choice));
  return next.length===choices.length?[]:next;
}

export type CardChoice={value:string;label:string};
export function filterCardRow(key:string,label:string,choices:CardChoice[],selected:string[],includeAll=true){
  const card=(value:string,text:string)=>`<button type="button" class="notice-card-choice" data-card-group="${key}" data-card-value="${h(value)}" aria-pressed="${value?selected.includes(value):!selected.length}"><span class="notice-card-dot" aria-hidden="true"></span>${h(text)}</button>`;
  return `<div class="notice-card-row" role="group" aria-label="${h(label)}"><span class="notice-card-label">${h(label)}</span><div class="notice-card-choices">${includeAll?card('','전체')+'<span class="notice-card-divider" aria-hidden="true"></span>':''}${choices.map(choice=>card(choice.value,choice.label)).join('')}</div></div>`;
}

/** Empty selection is the canonical All state, including after selecting every card. */
export function mountNoticeCardFilters(root:HTMLElement,state:NoticeCardState,sources:Source[],categories:string[],changed:()=>void){
  const scopes=[{value:'common',label:'공통'},{value:'department',label:'학과'}];
  const departments=[...new Set(sources.map(source=>source.department).filter((name):name is string=>!!name&&name!=='공통'))].sort((a,b)=>a.localeCompare(b,'ko'));
  state.scopes=state.scopes.filter(value=>scopes.some(scope=>scope.value===value));
  state.departments=state.departments.filter(value=>departments.includes(value));
  state.categories=state.categories.filter(value=>categories.includes(value));
  if(state.scopes.length===scopes.length)state.scopes=[];
  if(state.departments.length===departments.length)state.departments=[];
  if(state.categories.length===categories.length)state.categories=[];
  if(state.scopes[0]!=='department')state.departments=[];
  const scope=()=>state.scopes[0]||'all';
  const render=()=>{
    root.innerHTML=filterCardRow('scopes','공지 구분',scopes,state.scopes)
      +(scope()==='department'?filterCardRow('departments','학과',departments.map(name=>({value:name,label:name})),state.departments):'')
      +filterCardRow('categories','카테고리',categories.map(name=>({value:name,label:name})),state.categories);
  };
  root.onclick=event=>{
    const button=(event.target as HTMLElement).closest<HTMLButtonElement>('[data-card-group]');
    if(!button||!root.contains(button))return;
    const group=button.dataset.cardGroup as keyof NoticeCardState,value=button.dataset.cardValue||'';
    const choices=group==='scopes'?scopes.map(scope=>scope.value):group==='departments'?departments:categories;
    state[group]=toggleCardSelection(state[group],value,choices);
    if(scope()!=='department')state.departments=[];
    render();
    [...root.querySelectorAll<HTMLButtonElement>('[data-card-group]')]
      .find(card=>card.dataset.cardGroup===group&&card.dataset.cardValue===value)?.focus({preventScroll:true});
    changed();
  };
  render();
  return {
    apply(params:URLSearchParams){
      params.set('notice_scope',scope());
      state.departments.forEach(name=>params.append('departments',name));
      state.categories.forEach(name=>params.append('categories',name));
    },
    sourceCodes():string[]|null{
      if(scope()==='all')return null;
      return sources.filter(source=>{
        const group=source.notice_scope||(source.department&&source.department!=='공통'?'department':'common');
        return group===scope()&&(!state.departments.length||state.departments.includes(source.department||''));
      }).map(source=>source.code);
    },
    reset(){state.scopes=[];state.departments=[];state.categories=[];render();},
  };
}
