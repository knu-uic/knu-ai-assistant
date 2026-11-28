import './notice-metadata.css';
const h=(v:unknown)=>String(v??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]!));
const departmentLabels:Record<string,string>={computer:'컴퓨터공학과',software:'소프트웨어공학과',business:'경영학과'};
const studentLevelLabels:Record<string,string>={undergraduate:'학부생',graduate:'대학원생'};
const enrollmentLabels:Record<string,string>={enrolled:'재학생',on_leave:'휴학생',completed:'수료생',graduated:'졸업생'};
const scopes:Record<string,string>={all:'전체 대상',specified:'지정 대상'};
const periods:Record<string,string>={application:'신청',document_submission:'서류 제출',result_announcement:'결과 발표',event:'행사',registration:'등록',payment:'납부',other:'기타'};
const evidence=(v:any)=>v.source_text?`<p class="muted">근거: ${h(v.source_text)}</p>`:'';
const uniqueEvidence=(items:any[])=>[...new Set(items.map(v=>v.source_text).filter(Boolean))].map(source_text=>evidence({source_text})).join('');
const dimensions:[string,string,string,Record<string,string>,string][]=[
  ['grades','grade_scope','학년',{'1':'1학년','2':'2학년','3':'3학년','4':'4학년'},'grade'],
  ['department_codes','department_scope','학과',departmentLabels,'department'],
  ['student_levels','student_level_scope','교육 단계',studentLevelLabels,'student_level'],
  ['enrollment_statuses','enrollment_scope','재학 상태',enrollmentLabels,'enrollment_status'],
];
function audienceMarkup(n:any){
  if(n.audience){
    const a=n.audience;
    return dimensions.map(([key,scope,title,labels])=>{
      const values=(a[key]||[]).map(String);
      const field=key==='department_codes'?'departments':key;
      const names=Object.keys(labels).filter(code=>values.includes(code)).map(code=>labels[code]);
      return `<article data-audience-field="${key}"><strong>${title}</strong> · ${h(a[scope]==='specified'?names.join(', '):scopes[a[scope]||'all'])}${uniqueEvidence((a.evidence||[]).filter((v:any)=>v.field===field))}</article>`;
    }).join('');
  }
  // Older API responses expose one SQL row per value. Group those rows by field.
  return dimensions.map(([key,,title,labels,kind])=>{
    const rows=(n.audiences||[]).filter((v:any)=>v.kind===kind);
    if(!rows.length)return '';
    const values=[...new Set<string>(rows.map((v:any)=>String(v.value)))];
    const ordered=Object.values(labels).filter(label=>values.includes(label));
    ordered.push(...values.filter(value=>!ordered.includes(value)));
    return `<article data-audience-field="${key}"><strong>${title}</strong> · ${h(ordered.join(', '))}${uniqueEvidence(rows)}</article>`;
  }).join('')||'<p class="muted">저장된 대상 조건 없음</p>';
}
export function noticeMetadataMarkup(n:any){
  return `<section class="notice-metadata"><h3>대상</h3><div class="notice-audience-grid">${audienceMarkup(n)}</div>
  <h3>일정</h3>${n.periods?.length?n.periods.map((v:any)=>`<article><strong>${h(periods[v.kind]||v.kind)}</strong> · ${h(v.starts_on||'시작일 미상')} ~ ${h(v.ends_on||'종료일 미상')}${v.inferred_year?' <small>연도 추정</small>':''}${evidence(v)}</article>`).join(''):'<p class="muted">저장된 일정 없음</p>'}
  </section>`;
}
const options=(values:Record<string,string>,value:string)=>Object.entries(values).map(([k,v])=>`<option value="${k}" ${value===k?'selected':''}>${v}</option>`).join('');
export function mountNoticeMetadataEditor(root:HTMLElement,initial:any,changed:()=>void,sourceDepartment?:string|null){
  const value=structuredClone(initial||{posted_at:null,audiences:[],periods:[]});
  value.audience ||= {grade_scope:'all',grades:[],department_scope:'all',department_codes:[],student_level_scope:'all',student_levels:[],enrollment_scope:'all',enrollment_statuses:[],evidence:[]};
  const normalized=value.audience;
  for(const [key,scope] of dimensions){
    normalized[key] ||= [];
    if(normalized[scope]!=='specified')normalized[scope]='all';
  }
  const sourceCode=Object.keys(departmentLabels).find(code=>departmentLabels[code]===sourceDepartment)||(sourceDepartment==='소프트웨어학과'?'software':undefined);
  if(sourceCode){normalized.department_scope='specified';normalized.department_codes=[sourceCode]}

  normalized.student_level_scope ||= 'all';
  normalized.student_levels ||= [];
  const choices=(key:string,scope:string,title:string,labels:Record<string,string>)=>`<section class="audience-choice"><h4>${title}</h4><label>대상 범위<select data-scope="${scope}">${options(scopes,normalized[scope])}</select></label><div>${Object.entries(labels).map(([code,label])=>`<label><input type="checkbox" data-choice="${key}" value="${code}" ${normalized[key].map(String).includes(code)?'checked':''}>${h(label)}</label>`).join('')}</div></section>`;
  root.innerHTML=`<fieldset class="notice-metadata-editor"><legend>공지 메타데이터</legend><p>초안 저장 후 변경 반영하면 대상·일정과 검색 필터에 함께 적용됩니다. 근거가 없는 항목은 비워두세요.</p><label>게시일<input type="date" data-posted value="${h(value.posted_at)}"></label>
  <h3>대상 · 표준값 선택</h3><div class="metadata-fields">${choices('grades','grade_scope','학년',{'1':'1학년','2':'2학년','3':'3학년','4':'4학년'})}${choices('department_codes','department_scope','학과',departmentLabels)}${choices('student_levels','student_level_scope','교육 단계',studentLevelLabels)}${choices('enrollment_statuses','enrollment_scope','재학 상태',enrollmentLabels)}</div>
  <p class="muted">제한이 없는 항목은 전체 대상으로 조회합니다. 학과 게시판 공지는 수집 학과가 지정됩니다. 학과 코드는 현재 수집 중인 3개 학과를 기준으로 합니다.</p>
  <details><summary>대상 원문 근거</summary>${normalized.evidence.map((v:any,i:number)=>`<label>${h(v.field)}<textarea data-audience-evidence="${i}" maxlength="800">${h(v.source_text)}</textarea></label>`).join('')}<label>근거 항목<select data-new-evidence-field><option value="grades">학년</option><option value="departments">학과</option><option value="enrollment_statuses">재학 상태</option><option value="student_levels">교육 단계</option></select></label><label>추가 원문 근거<textarea data-new-evidence maxlength="800"></textarea></label></details>
  <h3>대표 일정</h3><div data-periods></div><button type="button" data-add="periods">일정 추가</button>
  </fieldset>`;
  if(sourceCode){
    root.querySelectorAll<HTMLInputElement|HTMLSelectElement>('[data-scope="department_scope"],[data-choice="department_codes"]').forEach(e=>{e.disabled=true});
  }
  const renderRows=()=>{
    root.querySelector<HTMLButtonElement>('[data-add="periods"]')!.hidden=value.periods.length>0;
    root.querySelector('[data-periods]')!.innerHTML=value.periods.map((v:any,i:number)=>`<article class="metadata-row" data-index="${i}"><label>종류<select data-key="kind">${options(periods,v.kind)}</select></label><label>시작일<input type="date" data-key="starts_on" value="${h(v.starts_on)}"></label><label>종료일<input type="date" data-key="ends_on" value="${h(v.ends_on)}"></label><label><input type="checkbox" data-key="inferred_year" ${v.inferred_year?'checked':''}>연도 추정</label><label>원문 근거<textarea data-key="source_text" maxlength="800">${h(v.source_text)}</textarea></label><button type="button" data-remove>삭제</button></article>`).join('');
  };
  renderRows();
  const read=()=>{
    for(const [scope,key] of [['grade_scope','grades'],['department_scope','department_codes'],['enrollment_scope','enrollment_statuses'],['student_level_scope','student_levels']]){
      normalized[scope]=(root.querySelector(`[data-scope="${scope}"]`) as HTMLSelectElement).value;
      normalized[key]=normalized[scope]==='specified'?Array.from(root.querySelectorAll<HTMLInputElement>(`[data-choice="${key}"]:checked`)).map(e=>key==='grades'?Number(e.value):e.value):[];
    }
    root.querySelectorAll<HTMLTextAreaElement>('[data-audience-evidence]').forEach(e=>{normalized.evidence[Number(e.dataset.audienceEvidence)].source_text=e.value});
    value.posted_at=(root.querySelector('[data-posted]') as HTMLInputElement).value||null;
    root.querySelectorAll<HTMLElement>('.metadata-row').forEach(row=>{
      const v=value.periods[Number(row.dataset.index)];
      row.querySelectorAll<HTMLInputElement|HTMLSelectElement|HTMLTextAreaElement>('[data-key]').forEach(e=>{v[e.dataset.key!]=e instanceof HTMLInputElement&&e.type==='checkbox'?e.checked:e.value||(e.dataset.key==='source_text'?'':null)});
    });
    return value;
  };
  root.addEventListener('input',event=>{
    const input=event.target as HTMLInputElement;
    if(input.matches('[data-choice]')&&input.checked){const scope=({grades:'grade_scope',department_codes:'department_scope',enrollment_statuses:'enrollment_scope',student_levels:'student_level_scope'} as Record<string,string>)[input.dataset.choice!];(root.querySelector(`[data-scope="${scope}"]`) as HTMLSelectElement).value='specified'}
    if(input.matches('[data-scope]')&&input.value!=='specified'){
      const key=({grade_scope:'grades',department_scope:'department_codes',enrollment_scope:'enrollment_statuses',student_level_scope:'student_levels'} as Record<string,string>)[input.dataset.scope!];
      root.querySelectorAll<HTMLInputElement>(`[data-choice="${key}"]`).forEach(e=>{e.checked=false});
    }
    changed();
  });
  root.addEventListener('click',event=>{
    const button=(event.target as HTMLElement).closest<HTMLButtonElement>('button');if(!button)return;
    if(button.dataset.add==='periods'&&!value.periods.length){read();value.periods.push({kind:'application',starts_on:null,ends_on:null,source_text:'',inferred_year:false});renderRows();changed()}
    if(button.hasAttribute('data-remove')){read();const row=button.closest<HTMLElement>('.metadata-row')!;value.periods.splice(Number(row.dataset.index),1);renderRows();changed()}
  });
  return ()=>{
    for(const input of root.querySelectorAll<HTMLInputElement|HTMLTextAreaElement>('input,textarea'))if(!input.reportValidity())throw new Error('메타데이터 입력값을 확인하세요.');
    const result=structuredClone(read());
    const extraEvidence=(root.querySelector('[data-new-evidence]') as HTMLTextAreaElement).value.trim();
    if(extraEvidence)result.audience.evidence.push({field:(root.querySelector('[data-new-evidence-field]') as HTMLSelectElement).value,source_text:extraEvidence});
    delete result.audiences;
    delete result.application;
    result.audience.evidence.forEach((e:any)=>delete e.confidence);
    result.periods.forEach((p:any)=>delete p.confidence);
    for(const [scope,key] of [['grade_scope','grades'],['department_scope','department_codes'],['enrollment_scope','enrollment_statuses'],['student_level_scope','student_levels']]){
      if(result.audience[scope]==='specified'&&!result.audience[key].length)throw new Error('지정 대상을 하나 이상 선택하세요.');
    }
    for(const p of result.periods)if((!p.starts_on&&!p.ends_on)||(p.starts_on&&p.ends_on&&p.starts_on>p.ends_on))throw new Error('일정의 시작일·종료일을 확인하세요.');
    return result;
  };
}
