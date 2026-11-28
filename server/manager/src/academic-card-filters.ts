import {filterCardRow,toggleCardSelection} from './notice-card-filters';

export type AcademicCardState={documentType:'curriculum'|'guide';departments:string[]};
type AcademicSource={code:string;department:string|null;academic_type:'curriculum'|'guide'};

export function mountAcademicCardFilters(root:HTMLElement,state:AcademicCardState,sources:AcademicSource[],changed:()=>void){
  const types=[{value:'curriculum',label:'교과과정'},{value:'guide',label:'안내'}];
  const departments=[...new Set(sources.filter(source=>source.academic_type==='curriculum').map(source=>source.department)
    .filter((value):value is string=>!!value&&value!=='공통'))].sort((a,b)=>a.localeCompare(b,'ko'));
  state.departments=state.departments.filter(value=>departments.includes(value));
  if(state.departments.length===departments.length||state.documentType!=='curriculum')state.departments=[];
  const render=()=>{
    root.innerHTML=filterCardRow('documentType','문서 구분',types,[state.documentType],false)
      +(state.documentType==='curriculum'?filterCardRow('departments','학과',departments.map(name=>({value:name,label:name})),state.departments):'');
  };
  root.onclick=event=>{
    const button=(event.target as HTMLElement).closest<HTMLButtonElement>('[data-card-group]');
    if(!button||!root.contains(button))return;
    const group=button.dataset.cardGroup,value=button.dataset.cardValue||'';
    if(group==='documentType'){
      if(value===state.documentType)return;
      if(value!=='curriculum'&&value!=='guide')return;
      state.documentType=value;state.departments=[];
    }else if(group==='departments')state.departments=toggleCardSelection(state.departments,value,departments);
    else return;
    render();
    [...root.querySelectorAll<HTMLButtonElement>('[data-card-group]')]
      .find(card=>card.dataset.cardGroup===group&&card.dataset.cardValue===value)?.focus({preventScroll:true});
    changed();
  };
  const codes=()=>sources.filter(source=>source.academic_type===state.documentType&&
    (!state.departments.length||state.departments.includes(source.department||''))).map(source=>source.code);
  render();
  return {
    apply(params:URLSearchParams){
      params.set('academic_type',state.documentType);
      if(state.documentType==='curriculum'&&state.departments.length)codes().forEach(code=>params.append('source_codes',code));
    },
    sourceCodes:codes,
    reset(){state.documentType='curriculum';state.departments=[];render();},
  };
}
