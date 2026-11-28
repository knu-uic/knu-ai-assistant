import { openCellSplit } from "./table-split";
import { Editor, Node, Extension } from '@tiptap/core';
import StarterKit from '@tiptap/starter-kit';
import { TableKit } from '@tiptap/extension-table';
import DOMPurify from 'dompurify';
import './document-editor.css';
import { mountNoticeMetadataEditor } from './notice-metadata';


// Source locations are JSON attributes; HTML is only the editor's DOM view.
const sourceMeta=Extension.create({name:'sourceMeta',addGlobalAttributes(){return [{types:['paragraph','heading','table','blockquote','bulletList','orderedList','listItem','codeBlock'],attributes:{block_id:{default:null,rendered:false},source:{default:null,rendered:false}}}]}});
const sourceImage=Node.create({name:'sourceImage',group:'block',atom:true,
 addAttributes(){return {block_id:{default:null,rendered:false},source:{default:null,rendered:false},image:{default:null,rendered:false}}},
 parseHTML(){return []},renderHTML({node}){return ['div',{'class':'source-image-reference'},`원본 이미지 · ${node.attrs.image?.label||node.attrs.image?.number||''}`]}});

type Api = (path:string, init?:RequestInit)=>Promise<any>;
const h=(v:unknown)=>String(v??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]!));
export async function openDocumentEditor(id:number,api:Api,onPublished:()=>void){
  let state=await api(`/notices/${id}/editorial`);
  if(!state.document_type)throw new Error('문서 유형을 확인할 수 없습니다. 서버를 다시 실행해 최신 편집 API를 적용하세요.');
  const isNotice=state.document_type==='notice',isCurriculum=state.document_type==='curriculum';
  const metadata=state.draft?.notice_metadata;
  const audience=metadata?.audience;
  if(isNotice&&(!metadata||!audience||!Array.isArray(metadata.periods)||
      !['grades','department_codes','student_levels','enrollment_statuses','evidence'].every(key=>Array.isArray(audience[key]))||
      !['grade_scope','department_scope','student_level_scope','enrollment_scope'].every(key=>typeof audience[key]==='string'))){
    throw new Error('편집 API에서 공지 메타데이터를 불러오지 못했습니다. 대시보드에서 서버 종료 후 서버 실행을 눌러 최신 API로 다시 시작하세요. 저장값을 보호하기 위해 빈 편집 화면은 열지 않습니다.');
  }
  const draft=structuredClone(state.draft), initial=structuredClone(state.original||draft);
  const dialog=document.createElement('dialog');dialog.className='document-editor-dialog';
  const c=draft.curriculum||{};
  dialog.innerHTML=`<div class="editor-head"><div><span class="editor-kicker">DOCUMENT EDITOR</span><h2>문서 편집</h2></div><div class="editor-head-actions"><button type="button" data-toggle-settings aria-label="문서 설정 패널" aria-expanded="true" title="문서 설정 패널"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><rect x="3" y="4" width="18" height="16" rx="2"/><path d="M15 4v16"/></svg></button><button type="button" data-close aria-label="닫기" title="닫기"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" aria-hidden="true"><path d="m6 6 12 12M18 6 6 18"/></svg></button></div></div>
  <div class="editor-workspace"><section class="editor-document-pane" aria-label="문서 편집 영역">
  <div class="editor-document-heading"><label class="editor-title-field">문서 제목<input data-title value="${h(draft.title)}"></label><label class="editor-target-field">편집 대상<select data-target><option value="body">본문</option>${draft.assets.map((a:any)=>`<option value="${a.id}">${h(a.filename||'첨부 '+a.id)}</option>`).join('')}</select></label></div>
  <div class="editor-toolbar" role="toolbar" aria-label="문서·표 편집"></div>
  <div class="visual-document-editor"></div>
  <details class="editor-original"><summary>추출 당시 원문 비교</summary><div data-original class="markdown-content"></div></details>
  </section><aside class="editor-settings" aria-label="문서 설정">
  <div class="editor-settings-heading"><strong>${isCurriculum?'교육과정 설정':'문서 설정'}</strong><span>${isCurriculum?'학과 · 적용 입학연도 · 입학 유형':isNotice?'대상 · 일정 · 문서 정보':'문서 정보'}</span></div>
  ${!isCurriculum?`<details class="editor-settings-section"><summary>문서 정보</summary><div class="editor-settings-content"><label>요약<textarea data-summary rows="3">${h(draft.summary)}</textarea></label></div></details>`:''}
  ${isCurriculum?`<details class="editor-settings-section" open><summary>교육과정 적용 정보</summary><div class="editor-settings-content"><div class="editor-source-department"><span>학과</span><strong>${h(state.source_department||'수집 소스에서 확인되지 않음')}</strong><small>수집 소스 기준</small></div><fieldset class="editor-curriculum"><legend>적용 입학연도</legend><label>시작 입학연도<input data-start type="number" min="1900" max="2200" value="${h(c.admission_year_start)}"></label><label>종료 입학연도<input data-end type="number" min="1900" max="2200" value="${h(c.admission_year_end)}" placeholder="제한 없음"></label><label>입학 유형<select data-admission><option value="freshman">신입학</option><option value="transfer" ${c.admission_type==='transfer'?'selected':''}>편입학</option></select></label><p>초안은 변경 반영 시 적용됩니다.</p></fieldset></div></details>`:''}
  ${isNotice?'<details class="editor-settings-section" open><summary>대상 및 일정</summary><div class="editor-settings-content" data-notice-metadata></div></details>':''}
  </aside></div>
  <div class="editor-discard" data-discard hidden role="alert" aria-label="저장하지 않은 변경사항">
    <p>저장하지 않은 변경사항을 버리고 닫을까요?</p>
    <button type="button" data-keep-editing>계속 편집</button><button type="button" data-discard-close class="danger">변경사항 버리고 닫기</button>
  </div><div class="editor-footer"><span data-status role="status"></span><button data-save>초안 저장</button><button data-publish>변경 반영</button></div>`;
  document.body.append(dialog);
  const get=<T extends HTMLElement>(q:string)=>dialog.querySelector<T>(q)!;
  let target='body',dirty=false,busy=false;
  const text=()=>target==='body'?draft.body_editor:draft.assets.find((a:any)=>String(a.id)===target).editor;
  const status=get<HTMLElement>('[data-status]');
  const render=()=>{
    const savedStatus=state.status==='draft'?'초안 저장됨 · 아직 반영하지 않음':state.published_version!=null?'변경 반영 완료':'저장된 문서';
    status.textContent=busy?'처리 중…':dirty?'저장되지 않은 변경사항':savedStatus;
    get<HTMLButtonElement>('[data-close]').disabled=busy;
    get<HTMLButtonElement>('[data-save]').disabled=busy;
    get<HTMLButtonElement>('[data-publish]').disabled=busy||dirty||state.version===0;
  };
  const changed=()=>{dirty=true;render()};
  const readMetadata=isNotice?mountNoticeMetadataEditor(get('[data-notice-metadata]'),draft.notice_metadata,changed,state.source_department):null;
  const editor=new Editor({element:get('.visual-document-editor'),extensions:[StarterKit,sourceMeta,sourceImage,TableKit.configure({table:{resizable:true}})],content:text(),onUpdate:({editor})=>{if(target==='body')draft.body_editor=editor.getJSON();else draft.assets.find((a:any)=>String(a.id)===target).editor=editor.getJSON();changed()}});
  const original=()=>{get('[data-original]').innerHTML=DOMPurify.sanitize(target==='body'?initial.body_preview:(initial.assets.find((a:any)=>String(a.id)===target)?.preview||''))};original();
  const actions:[string,()=>boolean][]=[['실행 취소',()=>editor.chain().focus().undo().run()],['다시 실행',()=>editor.chain().focus().redo().run()],['굵게',()=>editor.chain().focus().toggleBold().run()],['표 추가',()=>editor.chain().focus().insertTable({rows:3,cols:3,withHeaderRow:true}).run()],['위에 행 추가',()=>editor.chain().focus().addRowBefore().run()],['아래에 행 추가',()=>editor.chain().focus().addRowAfter().run()],['행 삭제',()=>editor.chain().focus().deleteRow().run()],['왼쪽 열 추가',()=>editor.chain().focus().addColumnBefore().run()],['오른쪽 열 추가',()=>editor.chain().focus().addColumnAfter().run()],['열 삭제',()=>editor.chain().focus().deleteColumn().run()],['셀 병합',()=>editor.chain().focus().mergeCells().run()],['셀 나누기',()=>openCellSplit(editor,dialog,status)],['머리글 행 전환',()=>editor.chain().focus().toggleHeaderRow().run()],['머리글 셀 전환',()=>editor.chain().focus().toggleHeaderCell().run()],['표 삭제',()=>editor.chain().focus().deleteTable().run()]];
  const glyphs=['<path d="M9 5 4 10l5 5M4 10h9a6 6 0 0 1 6 6v3"/>','<path d="m15 5 5 5-5 5m5-5h-9a6 6 0 0 0-6 6v3"/>','<path d="M7 4h6a4 4 0 0 1 0 8H7zm0 8h7a4 4 0 0 1 0 8H7z"/>'];
  let group:HTMLElement;
  actions.forEach(([label,command],index)=>{
    if([0,3,4,7,10,12,14].includes(index)){group=document.createElement('div');group.className='editor-tool-group';get('.editor-toolbar').append(group);}
    const b=document.createElement('button');b.type='button';b.title=label;b.setAttribute('aria-label',label);
    if(index<3){b.className='editor-tool-icon';b.innerHTML=`<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${glyphs[index]}</svg>`;}else b.textContent=label;
    if(label.endsWith('삭제'))b.classList.add('editor-tool-danger');
    b.onmousedown=e=>e.preventDefault();b.onclick=()=>{if(!command())status.textContent='셀 또는 표를 먼저 선택하세요.'};group.append(b);
  });
  get<HTMLButtonElement>('[data-toggle-settings]').onclick=()=>{
    const collapsed=dialog.classList.toggle('editor-settings-hidden');
    get('[data-toggle-settings]').setAttribute('aria-expanded',String(!collapsed));
  };
  get<HTMLSelectElement>('[data-target]').onchange=()=>{target=get<HTMLSelectElement>('[data-target]').value;editor.commands.setContent(text(),{emitUpdate:false});original()};
  dialog.querySelectorAll('input,textarea,select:not([data-target])').forEach(e=>e.addEventListener('input',changed));
  const act=async(fn:()=>Promise<void>)=>{busy=true;render();let error='';try{await fn()}catch(e){error=String(e)}finally{busy=false;render();if(error)status.textContent=error}};
  get<HTMLButtonElement>('[data-save]').onclick=()=>void act(async()=>{const meta=isCurriculum?{admission_year_start:Number(get<HTMLInputElement>('[data-start]').value),admission_year_end:get<HTMLInputElement>('[data-end]').value?Number(get<HTMLInputElement>('[data-end]').value):null,admission_type:get<HTMLSelectElement>('[data-admission]').value}:null;state=await api(`/notices/${id}/editorial`,{method:'PUT',body:JSON.stringify({version:state.version,source_token:state.source_token,title:get<HTMLInputElement>('[data-title]').value,summary:isCurriculum?undefined:get<HTMLTextAreaElement>('[data-summary]').value,body_editor:draft.body_editor,assets:draft.assets.map((a:any)=>({id:a.id,editor:a.editor})),curriculum:meta,notice_metadata:readMetadata?.()})});dirty=false;discard.hidden=true});
  get<HTMLButtonElement>('[data-publish]').onclick=()=>void act(async()=>{state=await api(`/notices/${id}/editorial/publish`,{method:'POST',body:JSON.stringify({version:state.version})});onPublished()});
  const discard=get<HTMLElement>('[data-discard]');
  const keepEditing=()=>{discard.hidden=true;get<HTMLButtonElement>('[data-close]').focus()};
  const close=()=>{
    if(busy)return;
    if(dirty){
      // Native window.confirm is not reliably implemented by the Tauri WebView.
      // Keep the decision inside this modal so no native dialog is required.
      discard.hidden=false;
      discard.scrollIntoView({block:'nearest'});
      get<HTMLButtonElement>('[data-keep-editing]').focus();
      return;
    }
    dialog.close();
  };
  get<HTMLButtonElement>('[data-close]').onclick=close;
  get<HTMLButtonElement>('[data-keep-editing]').onclick=keepEditing;
  get<HTMLButtonElement>('[data-discard-close]').onclick=()=>{if(!busy)dialog.close()};
  dialog.oncancel=e=>{e.preventDefault();if(!discard.hidden)keepEditing();else close()};
  dialog.onclose=()=>{editor.destroy();dialog.remove()};render();dialog.showModal();
}
