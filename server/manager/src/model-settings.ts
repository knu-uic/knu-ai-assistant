import {escapeHtml as h} from '../shared/model-providers/providers';
import {refreshIcon} from './console-ui';
import {settingsPopup} from './settings-popup';
import {modelReasoningMarkup} from './model-reasoning';

const paths:Record<string,string>={
  notice:'<path d="M5 3h10l4 4v14H5zM15 3v5h4M8 12h8M8 16h5"/>',
  chat:'<path d="M4 4h16v12H9l-5 4zM8 8h8M8 12h5"/>',
  embedding:'<rect x="3" y="3" width="7" height="7" rx="2"/><rect x="14" y="3" width="7" height="7" rx="2"/><rect x="3" y="14" width="7" height="7" rx="2"/><rect x="14" y="14" width="7" height="7" rx="2"/>',
  reranker:'<path d="M4 6h16M7 12h13M10 18h10M4 10v10m-3-3 3 3 3-3"/>',
  ocr:'<path d="M8 3H4v4m12-4h4v4M4 17v4h4m12-4v4h-4M7 9h10M7 12h10M7 15h6"/>',
  save:'<path d="M19 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h12l4 4v12a2 2 0 0 1-2 2ZM7 3v6h10M7 21v-8h10v8"/>',
  test:'<path d="m9 3 6 0M10 3v6l-6 10a1 1 0 0 0 1 2h14a1 1 0 0 0 1-2L14 9V3M8 14h8"/>',
  download:'<path d="M12 3v12m-5-5 5 5 5-5M4 17v4h16v-4"/>',
  delete:'<path d="M3 6h18M9 6V3h6v3M6 6l1 15h10l1-15M10 10v7M14 10v7"/>',
};
const icon=(name:string)=>`<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.65" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${paths[name]||paths.notice}</svg>`;
const button=(id:string,text:string,name:string,kind='secondary',attributes='')=>`<button id="${id}" type="button" class="model-button ${kind}" ${attributes}>${icon(name)}<span>${text}</span></button>`;
const refresh=(id:string)=>`<button id="${id}" type="button" class="model-button model-refresh secondary" aria-label="모델 목록 새로고침" title="모델 목록 새로고침">${refreshIcon}</button>`;
const heading=(name:string,title:string,description:string,toggle='')=>`<div class="model-card-heading"><span class="model-card-icon">${icon(name)}</span><div><h3>${title}</h3><p>${description}</p></div>${toggle}</div>`;
const footer=(result:string,actions:string,status='')=>`<footer class="model-card-footer"><div id="${result}" class="model-card-feedback" role="status">${status}</div><div class="actions">${actions}</div></footer>`;
const toggle=(id:string,text:string,enabled:boolean,label=text)=>`<label class="switch-label model-toggle"><input id="${id}" type="checkbox" aria-label="${label}" ${enabled?'checked':''}/><span>${text}</span></label>`;
const details=(title:string,content:string)=>`<details class="model-advanced"><summary>${title}<svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.5" aria-hidden="true"><path d="m6 8 4 4 4-4"/></svg></summary><div class="model-advanced-fields">${content}</div></details>`;

function embeddingDatasets(items:any[],current:any,formatBytes:(value:unknown)=>string){
  const active=items.find(item=>item.active),selected=active||current,others=items.filter(item=>!item.active);
  const labels:Record<string,string>={ready:'준비 완료',building:'생성 중',stale:'동기화 필요',failed:'실패'};
  const stats=(item:any)=>`<div class="model-dataset-stats">${[['공지',`${item.completed_notices} / ${item.total_notices}건`],['청크',`${item.total_chunks}개`],['용량',formatBytes(item.bytes)],['문서 분할',`${item.chunk_size}자 · 중첩 ${item.chunk_overlap}자`]].map(([label,value])=>`<div><span>${label}</span><strong>${h(value)}</strong></div>`).join('')}</div>`;
  return `<details class="model-current model-dataset-library"><summary><span class="model-current-heading"><span>현재 사용 중</span><strong>${h(selected.model)}</strong><small>${h(selected.provider)} · ${h(selected.dimension)}차원</small></span><span class="model-dataset-disclosure">데이터셋 관리${items.length?`<span>${items.length}</span>`:''}<svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.5" aria-hidden="true"><path d="m6 8 4 4 4-4"/></svg></span></summary><div class="model-dataset-body">
    ${active?`${stats(active)}${active.status!=='ready'?`<span class="dataset-state ${h(active.status)}">${h(labels[active.status]||active.status)}</span>`:''}${active.error?`<p class="error">${h(active.error)}</p>`:''}`:'<p class="model-dataset-empty">저장된 데이터셋 정보가 없습니다.</p>'}
    ${others.length?`<div class="model-saved-heading"><h4>보관된 데이터셋</h4><span>${others.length}개</span></div><div class="embedding-datasets">${others.map(item=>`<div class="embedding-dataset"><div><div class="dataset-title"><strong title="${h(item.model)}">${h(item.model)}</strong><span class="dataset-state ${h(item.status)}">${h(labels[item.status]||item.status)}</span></div><small>${h(item.provider)} · ${h(item.dimension)}차원 · ${formatBytes(item.bytes)}</small><small>공지 ${h(item.completed_notices)} / ${h(item.total_notices)}건 · 청크 ${h(item.total_chunks)}개 · ${h(item.chunk_size)}자 / 중첩 ${h(item.chunk_overlap)}자</small>${item.error?`<p class="error">${h(item.error)}</p>`:''}${item.status==='building'?`<div class="dataset-progress"><i style="width:${item.total_notices?Math.min(100,Math.round(item.completed_notices/item.total_notices*100)):0}%"></i></div>`:''}</div><div class="dataset-actions">${item.status==='ready'?`<button data-dataset-activate="${h(item.id)}" class="ghost">사용하기</button>`:''}${item.status!=='building'?`<button data-dataset-sync="${h(item.id)}" class="ghost">${item.status==='stale'?'동기화':'다시 생성'}</button><button data-dataset-delete="${h(item.id)}" data-dataset-name="${h(item.model)}" class="danger">삭제</button>`:''}</div></div>`).join('')}</div>`:''}
  </div></details>`;
}

const tabs = {
  embedding: ['임베딩', 'embedding'],
  reranker: ['리랭커', 'reranker'],
  document: ['문서 인식', 'ocr'],
  refine: ['공지 정제', 'notice'],
  chat: ['학생 대화', 'chat'],
} as const;
export type ModelTab = keyof typeof tabs;

function modelTabs(active: ModelTab) {
  return `<div class="model-tabs" role="tablist" aria-label="모델 용도">
    ${Object.entries(tabs).map(([id, [name, symbol]]) => `<button type="button" id="model-tab-${id}" role="tab" data-model-tab="${id}" aria-controls="model-panel-${id}" aria-selected="${active === id}" tabindex="${active === id ? 0 : -1}">${icon(symbol)}${name}</button>`).join('')}
  </div>`;
}

function tabPanel(id: ModelTab, active: ModelTab) {
  return `<section id="model-panel-${id}" class="model-tab-panel" role="tabpanel" data-model-panel="${id}" aria-labelledby="model-tab-${id}" ${active === id ? '' : 'hidden'}>`;
}

export function bindModelTabs(root: HTMLElement, onSelect: (tab: ModelTab) => void) {
  const buttons = [...root.querySelectorAll<HTMLButtonElement>('[data-model-tab]')];
  const select = (target: HTMLButtonElement) => {
    const tab = target.dataset.modelTab as ModelTab;
    if (target.getAttribute('aria-selected') === 'true') return;
    buttons.forEach(button => {
      button.setAttribute('aria-selected', String(button === target));
      button.tabIndex = button === target ? 0 : -1;
    });
    root.querySelectorAll<HTMLElement>('[data-model-panel]').forEach(panel => {
      panel.hidden = panel.dataset.modelPanel !== tab;
    });
    onSelect(tab);
  };
  buttons.forEach((button, index) => {
    button.onclick = () => select(button);
    button.onkeydown = event => {
      const next = event.key === 'Home' ? 0 : event.key === 'End' ? buttons.length - 1
        : event.key === 'ArrowLeft' ? (index + buttons.length - 1) % buttons.length
        : event.key === 'ArrowRight' ? (index + 1) % buttons.length : null;
      if (next === null) return;
      event.preventDefault();
      buttons[next].focus();
      select(buttons[next]);
    };
  });
}

function currentModel(model: string, status: string, id?: string) {
  return `<div class="model-current model-current-summary" ${id ? `id="${id}"` : ''}>
    <span class="model-current-heading"><span>현재 설정</span><strong>${h(model || '모델 미선택')}</strong></span>
    <small>${h(status)}</small>
  </div>`;
}

export function stoppedModelSettingsMarkup(active: ModelTab, downloadAvailable: boolean) {
  const downloads: Partial<Record<ModelTab, string>> = { embedding: 'BGE-M3', reranker: 'BGE Reranker v2 M3', document: 'MinerU Pro' };
  return `<div class="model-settings">${modelTabs(active)}${(Object.keys(tabs) as ModelTab[]).map(id => {
    const name = downloads[id];
    return `${tabPanel(id, active)}<article class="panel form model-card model-card-stopped">
      ${heading(tabs[id][1], name || tabs[id][0], name && downloadAvailable ? '다운로드를 시작하면 KNU 서버도 함께 실행됩니다.' : 'KNU 서버를 실행하면 설정을 볼 수 있어요.')}
      ${name && downloadAvailable ? `<div class="actions">${button(`download-${id}-stopped`, `${name} 다운로드`, 'download', 'primary', `data-stopped-download="${id}"`)}</div>` : ''}
    </article></section>`;
  }).join('')}<p class="model-settings-stopped-status" role="status"></p></div>`;
}

export function modelSettingsMarkup(s:any,options:{accounts:string;datasets:any[];rerankerStatus:any;documentStatus:any;rebuild:any;formatBytes:(value:unknown)=>string;accountCount:number;activeTab:ModelTab}){
  const r=s.refine,c=s.school_chat,e=s.embedding,rr=s.reranker;
  const active = options.activeTab;
  return `<div class="model-settings">${modelTabs(active)}
  ${tabPanel('refine', active)}
  <article class="panel form model-card">${heading('notice','공지 정제 모델','새로 수집하는 공지의 요약·분류·대상 정보를 정제합니다.')}
    <div class="model-card-fields">${currentModel(r.model, r.provider, 'refine-current')}<label>제공자<select id="refine-provider"><option value="vllm">vLLM (서버 연결)</option><option value="lmstudio">LM Studio (로컬)</option><option value="ollama">Ollama (로컬)</option><option value="openai-codex">Codex Auth (ChatGPT 계정)</option><option value="openai">OpenAI API (종량제)</option><option value="google">Gemini API (종량제)</option></select></label>
    <section id="codex-auth" class="model-codex-auth" aria-labelledby="codex-accounts-title" ${r.provider==='openai-codex'?'':'hidden'}><div class="model-codex-heading"><div><h4 id="codex-accounts-title">ChatGPT 계정</h4><p>공지 정제에 사용할 계정을 관리합니다.</p></div>${button('codex-login',options.accountCount>0?'계정 추가':'로그인','chat','primary')}</div><div id="login-state" role="status"></div><div id="codex-accounts">${options.accounts}</div></section>
    <label>모델<div class="model-picker"><select id="refine-model-select"><option value="">모델 목록을 불러오는 중…</option></select>${refresh('refine-refresh-models')}</div><input id="refine-model-name" value="${h(r.model)}" hidden/></label>
    ${settingsPopup('refine-connection','고급 설정 · 연결 및 추론',`${modelReasoningMarkup('refine-reasoning','추론 수준')}<div id="refine-generic-fields"><label>서버 주소<input id="refine-base-url" value="${h(r.base_url)}" placeholder="로컬 제공자 주소"/></label><label>API 키 <small>${r.has_api_key?'저장된 키 있음 · 비우면 유지':'인증이 필요한 서버만 입력'}</small><input id="refine-api-key" type="password" autocomplete="new-password"/></label>${button('import-refine-key','서버 API 키 가져오기','download','secondary','hidden')}</div>`)}</div>
    ${footer('refine-model-result',button('refine-test','연결 테스트','test')+button('refine-save','저장','save','primary'))}</article></section>
  ${tabPanel('chat', active)}
  <article class="panel form model-card">${heading('chat','학교 제공 대화 모델','학생에게 제공할 답변 모델을 설정합니다.',toggle('school-chat-enabled','학생에게 제공',c.enabled))}
    <div class="model-card-fields">${currentModel(c.model, c.enabled ? '학생에게 제공 중' : '제공 꺼짐', 'school-current')}<label>제공자<select id="school-chat-provider"><option value="vllm">vLLM (서버 연결)</option><option value="ollama">Ollama (로컬)</option><option value="lmstudio">LM Studio (로컬)</option><option value="openai">OpenAI API (학교 공용 키)</option><option value="google">Gemini API (학교 공용 키)</option></select></label>
    <label>모델<div class="model-picker"><select id="school-chat-model-select"><option value="">모델 목록을 불러오는 중…</option></select>${refresh('school-chat-refresh')}</div><input id="school-chat-model" value="${h(c.model)}" hidden/></label>
    ${settingsPopup('school-connection','고급 설정 · 연결 및 추론',`${modelReasoningMarkup('school-chat-reasoning','기본 추론 수준')}<label id="school-chat-base-wrap">서버 주소<input id="school-chat-base-url" value="${h(c.base_url)}" placeholder="http://127.0.0.1:11434/v1"/></label><div id="school-chat-key-wrap"><label>학교 API 키 <small>${c.has_api_key?'저장된 키 있음 · 비우면 유지':'서버 전용 설정 파일에 저장'}</small><input id="school-chat-api-key" type="password" autocomplete="new-password"/></label>${button('school-chat-import-key','서버 API 키 가져오기','download')}</div>`)}</div>
    ${footer('school-chat-result',button('school-chat-test','연결 테스트','test')+button('school-chat-save','저장','save','primary'))}</article></section>
  ${tabPanel('embedding', active)}
  <article class="panel form model-card">${heading('embedding','임베딩 모델','공지와 첨부 문서를 검색할 임베딩 모델을 설정합니다.')}
    <div class="model-card-fields">${embeddingDatasets(options.datasets,e,options.formatBytes)}
    <label>제공자<select id="embedding-provider">${s.capabilities.embedding_providers?.includes('mlx')||e.provider==='mlx'?'<option value="mlx">KNU 관리 · BGE-M3 (MLX)</option>':''}<option value="ollama">Ollama (로컬)</option><option value="lmstudio">LM Studio (로컬)</option><option value="openai">OpenAI API (종량제)</option><option value="google">Gemini API (종량제)</option></select></label>
    <label>모델<div class="model-picker"><select id="embedding-model-select"><option value="">모델 목록을 불러오는 중…</option></select>${refresh('refresh-embedding-models')}</div><input id="embedding-model-name" value="${h(e.model)}" hidden/></label>
    <div id="managed-embedding" class="model-download-controls" hidden><div id="managed-embedding-status" class="runtime-model-state" role="status"></div>${button('managed-embedding-prepare','BGE-M3 다운로드','download','primary')}</div>
    <label>출력 차원<select id="embedding-dimension"><option value="${h(e.dimension)}">${h(e.dimension)}차원</option></select><small id="embedding-dimension-help">모델이 지원하는 차원을 확인합니다.</small><input id="embedding-dimension-custom" type="number" min="1" max="4096" value="${h(e.dimension)}" hidden/></label>
    ${settingsPopup('embedding-connection','고급 설정 · 연결 및 문서 분할',`<label>서버 주소<input id="embedding-base-url" value="${h(e.base_url)}" placeholder="로컬 제공자 주소"/></label><label>API 키 <small>${e.has_api_key?'저장된 키 있음 · 비우면 유지':'인증이 필요한 서버만 입력'}</small><input id="embedding-api-key" type="password" autocomplete="new-password"/></label><div class="chunk-settings"><label>청크 크기 <small>문서를 나누는 글자 수</small><input id="embedding-chunk-size" type="number" min="64" max="4000" step="10" value="${h(e.chunk_size??280)}"/></label><label>청크 중첩 <small>앞 청크와 겹치는 글자 수</small><input id="embedding-chunk-overlap" type="number" min="0" max="3999" step="10" value="${h(e.chunk_overlap??80)}"/></label></div><p class="muted">기본값 280자 / 중첩 80자. 변경 시 원본 공지에서 새 청크를 생성합니다.</p>`)}</div>
    ${footer('embedding-result',button('test-embedding','연결 테스트','test')+button('replace-embedding','데이터셋 생성 후 교체','embedding','primary'),options.rebuild.state==='running'?`새 데이터셋 생성 중 ${h(options.rebuild.completed)} / ${h(options.rebuild.total)}`:options.rebuild.state==='failed'?`이전 생성 실패 · ${h(options.rebuild.error)}`:'')}</article>
  </section>${tabPanel('reranker', active)}
  <article class="panel form model-card">
    ${heading('reranker','리랭커','검색 결과의 관련성을 다시 평가합니다. 끄면 기본 검색 순서를 사용합니다.',toggle('reranker-enabled','사용',rr.enabled,'리랭커 사용'))}
    <div class="model-card-fields">
      ${currentModel(rr.model, '로컬')}
      <label>모델<select id="reranker-model">${(s.capabilities.reranker_models||[rr.model]).map((value:string)=>`<option value="${h(value)}" ${value===rr.model?'selected':''}>${h(value)}</option>`).join('')}</select></label>
      <div class="model-download-controls">
        <div id="reranker-status" class="runtime-model-state" role="status"></div>
        ${button('reranker-download','리랭커 다운로드','download','primary',options.rerankerStatus.installed?'hidden':'')}
      </div>
      ${details('고급 설정 · 모델 및 입력 길이',`<label>실행 방식<select id="reranker-provider"><option value="local">로컬 BGE CrossEncoder</option></select></label><label>입력 길이<select id="reranker-max-length"><option value="256">256 토큰</option><option value="512">512 토큰</option><option value="1024">1024 토큰</option></select></label><div class="model-maintenance">${button('reranker-delete','모델 삭제','delete','danger',options.rerankerStatus.installed?'':'hidden')}</div>`)}
    </div>
    ${footer('reranker-result',button('reranker-test','동작 테스트','test')+button('reranker-save','설정 저장','save','primary'))}
  </article>
  </section>
  ${tabPanel('document', active)}
  <article class="panel form model-card">
    ${heading('ocr','Document VLM','스캔 문서와 이미지에서 글자와 표를 읽습니다.',toggle('ocr-enabled','OCR 사용',options.documentStatus.enabled))}
    <div class="model-card-fields">
      ${currentModel('MinerU Pro', '문자 인식')}
      <div class="model-download-controls">
        <div id="ocr-status" class="runtime-model-state" role="status"></div>
        ${button('ocr-download','MinerU Pro 다운로드','download','primary','hidden')}
      </div>
      <p class="model-builtin-note">텍스트가 들어 있는 문서는 OCR을 켜지 않아도 읽을 수 있습니다.</p>
    </div>
    <div id="ocr-result" class="model-card-feedback" role="status"></div>
  </article></section></div>`;
}
