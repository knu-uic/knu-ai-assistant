import { mountAcademicCardFilters, type AcademicCardState } from "./academic-card-filters";
import { mountNoticeSearch } from "./notice-search";
import { mountNoticeCardFilters, type NoticeCardState } from "./notice-card-filters";
import {crawlSourceTree,bindCrawlSourceTree} from './crawl-source-tree';
import { fitDocumentTables } from "./table-fit";
import { mountNoticeSelection } from "./notice-selection";
import { CrawlNotifications } from "./crawl-notifications";
import { bindServerPower, serverOperation, updatePowerUI, type OfficeSetup } from "./server-lifecycle";
import { consoleIcon, refreshButton } from "./console-ui";
import { mountToolCatalog } from "./tool-catalog";
import { mountNetworkSettings, type NetworkStatus, type NetworkSettings } from "./network-settings";
import { loadAcademicPage, academicGroupMarkup, bindAcademicDetails, bindAcademicDeletes, loadCurriculumDetail, curriculumDetailMarkup, bindCurriculumYear, type CurriculumDetail, type AcademicGroup } from "./academic-list";
import { noticeMetadataMarkup } from "./notice-metadata";
import { canonicalCrawlRun } from "./crawl-progress";
import { collectionState, noticeAction, bindNoticeDownloads, collectionStep, noticeTitle, bindNoticeOriginals, noticeDeleteButton, bindNoticeDeletes, storedNoticeActions } from "./notice-action";
import { invoke } from "@tauri-apps/api/core";
import { bindModelProvider, updateProviderStatus } from "./model-providers";
import { bindModelTabs, modelSettingsMarkup, stoppedModelSettingsMarkup, type ModelTab } from "./model-settings";
import { documentModelPath, ensureModelServer, openModelSetup, shouldShowModelSetup, type DocumentModelStatus } from "./model-setup";
import { bindModelReasoning } from "./model-reasoning";
import { bindAnimatedDetails } from "./disclosure";
import { bindSettingsPopups, settingsPopup } from "./settings-popup";
import "./model-settings.css";
import { mountListSync } from "./list-sync";
import { documentMarkdown, documentPreview, attachmentTextMarkup, imageOcrStatusMarkup } from "./markdown";
import "./styles.css";
import "./auth.css";
import "./crawl.css";
import "./datasets.css";
import "./confirm.css";
import "./console-theme.css";
import "./notice-list.css";
import "./notice-detail.css";

type Runtime = { office_setup?:OfficeSetup|null; model_setup?:"first_launch"|"available"|null; operation?:"idle"|"starting"|"stopping"; operation_message?:string; operation_error?:string|null; running:boolean; api_running:boolean; worker_running:boolean; database_running:boolean; redis_running:boolean; deployment_mode:"standalone"|"development"|"native-development"; data_root:string; url:string; admin_token:string; server_root:string; python_path:string; logs:string[] };
type Notice = { id:number; title:string; url:string; source:string; category:string; posted_at:string|null; extraction_version:string|null; embedding_models:string[]; archived_at:string|null; storage_bytes:number; editorial?:{status:string;published_version:number|null} };
type NoticeRegistryItem = { url:string; title:string; source:string; source_code:string; posted_at:string|null; status:string; stage:string|null; collectable?:boolean; collection_scope?:'source'|'notice'; analysis_state?:string };
type Asset = { id:number; kind:string; filename:string|null; source_url:string; storage_path:string|null; mime_type:string|null; extracted_text:string|null; extra?:any };
type Account = { student_id:string; name:string|null; major:string|null; year:number|null; has_timetable:boolean; has_grade_distribution:boolean; has_cumulative_grades:boolean; has_graduation_credits:boolean; lms_course_count:number; lms_task_count:number; llm_accounts?:{id:string;provider:string;label:string;model:string;active:boolean}[] };
type CodexAccount = { id:string; label:string; email:string; account_id:string; active:boolean; added_at:string|null };
type NoticeTransferResult = { path:string; safetyBackup:string|null; notices:number; assets:number; chunks:number; datasets:number };
type DatabaseColumn = { name:string; type:string; nullable:boolean; default:string|null; kind?:"pk"|"fk"; references?:string|null };
type DatabaseTable = { name:string; label:string; group:string; description:string; row_count:number; columns:DatabaseColumn[] };

let runtime: Runtime;
let codexLoginTimer: number | null = null;
let viewPollTimer: number | null = null;
type CollectionSection = "data" | "academic" | "accounts" | "schema" | "crawl";
let activeCollectionSection: CollectionSection = "data";
let activeModelTab: ModelTab = "embedding";
const noticeCardState:NoticeCardState={scopes:[],departments:[],categories:[]};
const academicCardState:AcademicCardState={documentType:"curriculum",departments:[]};
let expandedProgressNotice = "";
let noticeDetailRequest = 0;
let releaseTableFit=()=>{};
let crawlQueueOpen = false;
let crawlNotifications:CrawlNotifications|null=null;
let crawlQueueExpanded = false;
let crawlQueueFilter: "all" | "waiting" | "complete" = "all";
let latestCrawlState: any = {};
let latestNoticeStorage: any = {};
let noticePage = 1;
const noticePageSize = 10;
const noticeFilterStates={notice:{category:"",from:"",to:"",archive:"all",version:"",search:"",sort:"posted_desc"},academic:{category:"",from:"",to:"",archive:"all",version:"",search:"",sort:"posted_desc"}};
const app = document.querySelector<HTMLDivElement>("#app")!;

document.addEventListener("pointerdown",event=>{if(crawlQueueOpen&&!(event.target as HTMLElement).closest("#header-context"))document.querySelector<HTMLButtonElement>(".queue-close")?.click()});
document.addEventListener("keydown",event=>{if(event.key==="Escape"&&crawlQueueOpen)document.querySelector<HTMLButtonElement>(".queue-close")?.click()});

function h(value: unknown) { return String(value ?? "").replace(/[&<>'"]/g, c => ({"&":"&amp;","<":"&lt;",">":"&gt;","'":"&#39;",'"':"&quot;"}[c]!)); }
function formatBytes(value:unknown){const bytes=Math.max(0,Number(value)||0);if(bytes<1000)return `${bytes} B`;const units=["KB","MB","GB","TB"];let size=bytes/1000,index=0;while(size>=1000&&index<units.length-1){size/=1000;index+=1;}return `${size>=100?size.toFixed(0):size>=10?size.toFixed(1):size.toFixed(2)} ${units[index]}`;}
function richText(value:unknown){const raw=String(value??"");const pattern=/\[([^\]\n]+)\]\((https?:\/\/[^\s)]+)\)|(https?:\/\/[^\s<]+)/g;let out="",last=0;for(const match of raw.matchAll(pattern)){const index=match.index??0;out+=h(raw.slice(last,index));const url=match[2]||match[3];const label=match[1]||url;out+=`<button class="text-link" data-external-url="${h(url)}">${h(label)}</button>`;last=index+match[0].length;}return out+h(raw.slice(last));}
function auth() { return { "Authorization": `Bearer ${runtime.admin_token}`, "Content-Type": "application/json" }; }
async function api(path:string, init:RequestInit={}) { let r:Response; try{r=await fetch(`${runtime.url}/api/admin${path}`, {...init, headers:{...auth(), ...(init.headers||{})}});}catch{throw new Error("KNU 서버에 연결할 수 없습니다. 대시보드에서 서버를 먼저 실행하세요.");} if(r.status===401)throw new Error("다른 KNU 서버 인스턴스가 실행 중입니다. 이전 Server Manager를 종료하고 대시보드에서 서버를 다시 시작하세요.");if(!r.ok) throw new Error((await r.json().catch(()=>({detail:r.statusText}))).detail); return r.json(); }
let noticeSubmissions = Promise.resolve();
function submitNoticeDownload(path:string, body:unknown) {
  const submission=noticeSubmissions.then(()=>api(path,{method:'POST',body:JSON.stringify(body)}));
  noticeSubmissions=submission.then(()=>{},()=>{});
  return submission;
}
function toast(message:string, error=false){ const el=document.createElement("div"); el.className=`toast ${error?"bad":""}`; el.textContent=message; document.body.append(el); setTimeout(()=>el.remove(),3200); }
function confirmAction(title:string,message:string,confirmLabel="확인"){return new Promise<boolean>(resolve=>{const dialog=document.createElement("dialog");dialog.innerHTML=`<div class="confirm-dialog"><h3>${h(title)}</h3><p>${h(message)}</p><div class="actions"><button type="button" class="ghost" data-confirm-cancel>취소</button><button type="button" class="danger" data-confirm-accept>${h(confirmLabel)}</button></div></div>`;document.body.append(dialog);let settled=false;const finish=(value:boolean)=>{if(settled)return;settled=true;dialog.close();dialog.remove();resolve(value)};dialog.querySelector<HTMLButtonElement>("[data-confirm-cancel]")!.onclick=()=>finish(false);dialog.querySelector<HTMLButtonElement>("[data-confirm-accept]")!.onclick=()=>finish(true);dialog.oncancel=e=>{e.preventDefault();finish(false)};dialog.showModal();});}
async function confirmAccountChange(button:HTMLButtonElement,options:{title:string;message:string;label:string;pending:string;success:string;run:()=>Promise<unknown>;refresh:()=>Promise<unknown>}){
  if(button.disabled)return;
  const original=button.textContent;button.disabled=true;let changed=false;
  try{
    if(!await confirmAction(options.title,options.message,options.label))return;
    button.textContent=options.pending;
    await options.run();changed=true;toast(options.success);
    await options.refresh();
  }catch(error){
    toast(`${changed?'처리는 완료됐지만 화면을 갱신하지 못했습니다':options.label+' 실패'}: ${String(error)}`,true);
  }finally{
    if(button.isConnected){button.disabled=false;button.textContent=original;}
  }
}
function stopViewPolling(){if(viewPollTimer!==null){window.clearTimeout(viewPollTimer);viewPollTimer=null;}}
function pollView(callback:()=>void,delay=1000){stopViewPolling();viewPollTimer=window.setTimeout(()=>{viewPollTimer=null;callback();},delay);}
function enableCornerResize(dialog:HTMLDialogElement){type ResizeState={pointerId:number;direction:string,startX:number;startY:number,left:number;top:number;width:number;height:number};let state:ResizeState|null=null;dialog.querySelectorAll<HTMLElement>("[data-dialog-resize]").forEach(handle=>{handle.onpointerdown=event=>{const rect=dialog.getBoundingClientRect();state={pointerId:event.pointerId,direction:handle.dataset.dialogResize||"se",startX:event.clientX,startY:event.clientY,left:rect.left,top:rect.top,width:rect.width,height:rect.height};handle.setPointerCapture(event.pointerId);dialog.classList.add("resizing");event.preventDefault()};handle.onpointermove=event=>{if(!state||state.pointerId!==event.pointerId)return;const dx=event.clientX-state.startX,dy=event.clientY-state.startY;let left=state.left,top=state.top,width=state.width,height=state.height;if(state.direction.includes("w")){left=Math.max(0,Math.min(state.left+state.width-420,state.left+dx));width=state.left+state.width-left}else if(state.direction.includes("e"))width=Math.max(420,Math.min(window.innerWidth-state.left,state.width+dx));if(state.direction.includes("n")){top=Math.max(0,Math.min(state.top+state.height-300,state.top+dy));height=state.top+state.height-top}else if(state.direction.includes("s"))height=Math.max(300,Math.min(window.innerHeight-state.top,state.height+dy));Object.assign(dialog.style,{left:`${left}px`,top:`${top}px`,right:"auto",bottom:"auto",width:`${width}px`,height:`${height}px`})};const finish=(event:PointerEvent)=>{if(!state||state.pointerId!==event.pointerId)return;state=null;dialog.classList.remove("resizing")};handle.onpointerup=finish;handle.onpointercancel=finish;});}

function shell(){
  app.classList.add("server-console");
  app.innerHTML=`<aside><div class="brand"><span class="mark">K</span><div><strong>KNU Server</strong><small>Independent Manager</small></div></div>
    <nav>${[["dashboard","대시보드"],["management","데이터 관리"],["models","모델 설정"],["tools","도구"],["network","네트워크"],["logs","서버 로그"]].map(([id,n],i)=>`<button data-tab="${id}" class="${i?'':'active'}"><span class="console-nav-icon">${consoleIcon(id)}</span>${n}</button>`).join("")}</nav>
    <div class="aside-foot"><span id="dot" class="dot"></span><span id="aside-state">확인 중</span></div></aside><main><header class="console-header" id="page-header"><div class="console-heading"><span id="page-icon">${consoleIcon("dashboard")}</span><div class="page-heading"><span id="page-kicker" class="console-eyebrow">SYSTEM OVERVIEW</span><h1 id="title">대시보드</h1><p id="subtitle">KNU 플러그인 서버와 수집 상태를 관리합니다.</p></div></div><div class="header-actions"><div id="header-context"></div>${refreshButton("refresh")}</div></header><section id="office-setup" class="panel office-setup" hidden>
      <h2>Office 문서 처리 준비</h2>
      <p id="office-setup-message" role="status" aria-live="polite"></p>
      <button id="office-setup-retry" type="button" hidden>다시 시도</button>
    </section><section id="view"></section></main>`;
  document.querySelectorAll<HTMLButtonElement>("nav button").forEach(b=>b.onclick=()=>openTab(b.dataset.tab!,b));
  document.querySelector<HTMLButtonElement>("#refresh")!.onclick=()=>openTab(document.querySelector<HTMLButtonElement>("nav button.active")!.dataset.tab!);
  const officeRetry = document.querySelector<HTMLButtonElement>("#office-setup-retry")!;
  officeRetry.onclick = async () => {
    officeRetry.disabled = true;
    try {
      await invoke("prepare_office");
      await refreshRuntime();
    } catch(error) {
      toast(String(error), true);
    } finally {
      officeRetry.disabled = false;
    }
  };
}

function updateOfficeSetup(setup?:OfficeSetup|null) {
  const panel = document.querySelector<HTMLElement>("#office-setup")!;
  panel.hidden = !setup || setup.phase === "ready";
  const message = panel.querySelector<HTMLElement>("#office-setup-message")!;
  const text = setup?.message ?? "";
  if (message.textContent !== text) message.textContent = text;
  panel.querySelector<HTMLButtonElement>("#office-setup-retry")!.hidden = setup?.phase !== "failed";
}
function setState(){ const phase=serverOperation(runtime);const busy=phase!=="idle";const on=runtime.running; document.querySelector("#dot")?.classList.toggle("on",on&&!busy);document.querySelector("#dot")?.classList.toggle("busy",busy);const state=document.querySelector("#aside-state");if(state)state.textContent=phase==='starting'?'서버 시작 중':phase==='stopping'?'서버 종료 중':on?'서버 실행 중':'서버 중지됨';updatePowerUI(app,runtime); updateOfficeSetup(runtime.office_setup); }

const pages: Record<string, { title: string; subtitle: string; kicker: string; render: () => Promise<void> }> = {
  dashboard: { title: "대시보드", subtitle: "API와 크롤러 워커를 한 곳에서 시작하고 종료합니다.", kicker: "SYSTEM OVERVIEW", render: dashboard },
  management: { title: "데이터 관리", subtitle: "공지·대학생활 문서와 학생 계정·포털 데이터를 관리합니다.", kicker: "DATA MANAGEMENT", render: collection },
  models: { title: "모델 설정", subtitle: "검색, 문서 인식, 공지 정제, 학생 대화 모델을 관리합니다.", kicker: "AI MODELS", render: model },
  tools: { title: "도구", subtitle: "KNU MCP와 KNU PICK의 도구를 확인합니다.", kicker: "MCP CATALOG", render: tools },
  network: { title: "네트워크", subtitle: "다른 PC·휴대폰·MCP 클라이언트가 접속할 서버 주소를 설정합니다.", kicker: "NETWORK SERVICES", render: network },
  logs: { title: "서버 로그", subtitle: "API와 worker 프로세스의 최근 출력을 확인합니다.", kicker: "SERVER LOGS", render: logs },
};

let pageRequest = 0;
async function openTab(id: string, button?: HTMLButtonElement) {
  const request = ++pageRequest;
  const page = pages[id];
  stopViewPolling();
  if (codexLoginTimer !== null) {
    clearInterval(codexLoginTimer);
    codexLoginTimer = null;
  }
  document.querySelectorAll("nav button").forEach(item => item.classList.remove("active"));
  (button || document.querySelector(`[data-tab="${id}"]`))?.classList.add("active");
  document.querySelector<HTMLElement>("main")!.dataset.page = id;
  const header = document.querySelector<HTMLElement>("#page-header")!;
  header.hidden = ["network", "dashboard", "tools"].includes(id);
  document.querySelector("#page-icon")!.innerHTML = consoleIcon(id);
  document.querySelector("#page-kicker")!.textContent = page.kicker;
  document.querySelector("#title")!.textContent = page.title;
  document.querySelector("#subtitle")!.textContent = page.subtitle;
  document.querySelector("#header-context")!.innerHTML = "";
  const view = document.querySelector<HTMLElement>("#view")!;
  view.innerHTML = '<div class="loading">불러오는 중…</div>';
  try {
    await page.render();
  } catch (error) {
    if (request !== pageRequest) return;
    header.hidden = false;
    view.innerHTML = `<div class="empty error">${h(error)}</div>`;
  }
}

async function refreshRuntime(){ runtime=await invoke<Runtime>("runtime_status"); setState();
}
const modelServer = {
  readRuntime: async () => { await refreshRuntime(); return runtime; },
  startServer: () => invoke("start_server"),
  prepareOffice: () => invoke("prepare_office"),
};
function showModelSetup() {
  openModelSetup({
    ...modelServer, dataRoot: runtime.data_root, serverRunning: runtime.running, api, formatBytes,
  });
}
async function dashboard(){ const environmentOpen=Boolean(document.querySelector<HTMLDetailsElement>(".console-environment")?.open);await refreshRuntime(); let status:any={}; if(runtime.running) status=await api("/status").catch(()=>({})); const v=document.querySelector("#view")!; v.innerHTML=`<section class="console-banner"><div class="console-banner-top"><div class="console-title">${consoleIcon("dashboard")}<div><span class="console-eyebrow">SYSTEM OVERVIEW</span><h2>서버 대시보드</h2></div></div><div class="console-banner-actions"><span id="server-state" class="console-badge ${runtime.running?'on':''}">${runtime.running?'서버 실행 중':'서버 중지됨'}</span><button id="power" class="power ${runtime.running?'stop':''}">${runtime.running?'서버 종료':'서버 실행'}</button>${refreshButton("dashboard-refresh")}</div></div><div id="server-operation" class="console-operation" role="status" aria-live="polite" hidden></div></section><div class="console-metrics four">${[["KNU API","api_running"],["크롤러 Worker","worker_running"],["PostgreSQL","database_running"],["Redis","redis_running"]].map(([label,key])=>{const external=runtime.deployment_mode==='development'&&['database_running','redis_running'].includes(key);return `<div><span>${label}</span><strong data-runtime-service="${key}" data-external="${external}">${external?'외부 서비스':runtime[key as keyof Runtime]?'실행 중':'중지됨'}</strong></div>`}).join('')}</div><div class="stats"><article><span>저장 공지</span><strong>${status.notice_count??'—'}</strong></article><article><span>사용자 계정</span><strong>${status.account_count??'—'}</strong></article><article><span>검토 필요</span><strong>${status.review_count??'—'}</strong></article></div><article class="panel"><h3>실행 구성</h3><dl><dt>배포 모드</dt><dd>${runtime.deployment_mode==='standalone'?'독립 실행형':runtime.deployment_mode==='native-development'?'독립 개발 환경':'기존 개발 환경'}</dd></dl><details class="console-environment"><summary>실행 환경 경로</summary><dl><dt>영구 데이터</dt><dd>${h(runtime.data_root)}</dd><dt>Python</dt><dd>${h(runtime.python_path)}</dd><dt>서버 소스</dt><dd>${h(runtime.server_root)}</dd></dl></details></article>`; document.querySelector<HTMLButtonElement>("#dashboard-refresh")!.onclick=()=>void dashboard();
  if(environmentOpen)document.querySelector<HTMLDetailsElement>(".console-environment")!.open=true;bindServerPower(app,{current:()=>runtime,read:()=>invoke<Runtime>("runtime_status"),changed:next=>{runtime=next;setState();},invoke:command=>invoke(command),complete:async()=>{if(document.querySelector<HTMLButtonElement>("nav button.active")?.dataset.tab==="dashboard")await dashboard();else await refreshRuntime();},error:message=>toast(message,true)}); }


async function tools() {
  await mountToolCatalog(document.querySelector<HTMLElement>("#view")!, () => api("/tools"), h);
}
function refreshModelSettings() {
  if (document.querySelector("main")?.dataset.page === "models") return openTab("models");
  return Promise.resolve();
}

function showStoppedModelSettings(view: HTMLElement) {
  view.innerHTML = stoppedModelSettingsMarkup(activeModelTab, Boolean(runtime.model_setup));
  const root = view.querySelector<HTMLElement>(".model-settings")!;
  const status = root.querySelector<HTMLElement>(".model-settings-stopped-status")!;
  const buttons = [...root.querySelectorAll<HTMLButtonElement>("[data-stopped-download]")];
  bindModelTabs(root, tab => { activeModelTab = tab; });
  buttons.forEach(button => { button.onclick = async () => {
    buttons.forEach(item => { item.disabled = true; });
    const target = button.dataset.stoppedDownload;
    try {
      await ensureModelServer(modelServer, message => { status.textContent = message; });
      status.textContent = "다운로드 상태를 확인하고 있어요.";
      if (target === "embedding") {
        await api("/settings/managed-embedding", { method: "POST" });
      } else if (target === "reranker") {
        const { installed, enabled, provider, model, max_length } = await api("/settings/reranker");
        if (!installed) await api("/settings/reranker/download", { method: "POST", body: JSON.stringify({ enabled, provider, model, max_length }) });
      } else {
        await api(`${documentModelPath}/download`, { method: "POST" });
      }
    } catch (error) {
      status.textContent = String(error);
      toast(String(error), true);
    } finally {
      buttons.forEach(item => { item.disabled = false; });
      if (root.isConnected && runtime.running) {
        await refreshModelSettings();
        if (target === "embedding" && document.querySelector("main")?.dataset.page === "models") {
          const provider = view.querySelector<HTMLSelectElement>("#embedding-provider");
          if (provider && provider.value !== "mlx" && [...provider.options].some(option => option.value === "mlx")) {
            provider.value = "mlx";
            provider.dispatchEvent(new Event("change", { bubbles: true }));
          }
        }
      }
    }
  }; });
}

async function model(){
  const view = document.querySelector<HTMLElement>("#view")!;
  const loading = view.firstElementChild;
  await refreshRuntime();
  if (!loading?.isConnected) return;
  if (!runtime.running) {
    showStoppedModelSettings(view);
    return;
  }
  const [s, accountData, rebuild,datasetData,rerankerStatus,documentStatus]=await Promise.all([api("/settings"), api("/auth/codex/accounts"),api("/settings/rebuild-embedding"),api("/settings/embedding-datasets"),api("/settings/reranker"),api(documentModelPath)]);
  if (!loading.isConnected) return;
  const refine=s.refine; const school=s.school_chat; const em=s.embedding; const rr=s.reranker; const codexAccounts:CodexAccount[]=accountData.items;
  view.innerHTML=modelSettingsMarkup(s,{accounts:codexAccountMarkup(codexAccounts),datasets:datasetData.items||[],rerankerStatus,documentStatus,rebuild,formatBytes,accountCount:codexAccounts.length,activeTab:activeModelTab});
  const updateModelSummary = (id: string, model: string, status: string) => {
    const summary = view.querySelector<HTMLElement>(`#${id}`);
    if (!summary) return;
    summary.querySelector("strong")!.textContent = model || "모델 미선택";
    summary.querySelector("small")!.textContent = status;
  };
  bindAnimatedDetails(document.querySelector<HTMLElement>('.model-settings')!);
  const refreshCodexAccounts=async()=>{
    const result=await api("/auth/codex/accounts");codexAccounts.splice(0,codexAccounts.length,...result.items);
    document.querySelector("#codex-accounts")!.innerHTML=codexAccountMarkup(codexAccounts);
    document.querySelector<HTMLButtonElement>("#codex-login")!.querySelector("span")!.textContent=codexAccounts.length?"계정 추가":"로그인";
    bindCodexAccountButtons(refreshCodexAccounts);
    if(refineProvider.value==="openai-codex")await refreshRefineModels();
  };
  document.querySelector<HTMLButtonElement>("#codex-login")!.onclick=()=>void startCodexLogin(refreshCodexAccounts);bindCodexAccountButtons(refreshCodexAccounts);
  const refineProvider=document.querySelector<HTMLSelectElement>("#refine-provider")!;refineProvider.value=refine.provider;
  const refineModelInput=document.querySelector<HTMLInputElement>("#refine-model-name")!;const refineModelSelect=document.querySelector<HTMLSelectElement>("#refine-model-select")!;
  const refineBaseInput=document.querySelector<HTMLInputElement>("#refine-base-url")!;const refineKeyInput=document.querySelector<HTMLInputElement>("#refine-api-key")!;
  const refineSave=document.querySelector<HTMLButtonElement>("#refine-save")!;
  const refineResult=document.querySelector<HTMLElement>("#refine-model-result")!;
  const refineConnection=()=>({provider:refineProvider.value,model:refineModelInput.value,base_url:refineBaseInput.value,api_key:refineKeyInput.value||null});
  const refineReasoning=bindModelReasoning("refine-reasoning",{
    connection:refineConnection,saved:()=>s.refine,save:refineSave,
    load:(connection,signal)=>api("/settings/refine/reasoning",{method:"POST",body:JSON.stringify(connection),signal}),
  });
  const refineValues=()=>({...refineConnection(),purpose:"refine",reasoning_effort:refineReasoning.choice});
  let refineModelsRequest:AbortController|undefined;
  const refreshRefineModels=async()=>{
    refineModelsRequest?.abort();
    const codex=refineProvider.value==="openai-codex";
    const needsLogin=codex&&!codexAccounts.length;
    document.querySelector<HTMLButtonElement>("#refine-refresh-models")!.disabled=needsLogin;
    refineModelSelect.disabled=true;
    if(needsLogin){
      updateProviderStatus(refineProvider, { state: "neutral", label: "로그인 필요" });
      refineModelSelect.replaceChildren(new Option("먼저 ChatGPT 계정으로 로그인하세요",""));
      refineModelInput.value="";
      refineResult.textContent="";
      refineReasoning.unavailable("먼저 ChatGPT 계정으로 로그인하세요");
      return;
    }
    updateProviderStatus(refineProvider, { state: "checking", label: "확인 중" });
    refineReasoning.loading();
    const request=new AbortController();
    refineModelsRequest=request;
    refineModelSelect.replaceChildren(new Option("모델 목록을 불러오는 중…",""));
    try{
      const r=codex?await api("/auth/codex/models",{signal:request.signal}):await api("/settings/models",{
        method:"POST",body:JSON.stringify(refineConnection()),signal:request.signal,
      });
      if(request.signal.aborted||!refineModelSelect.isConnected)return;
      updateProviderStatus(refineProvider, { state: "connected", label: "연결됨" });
      setModelOptions(refineModelSelect,r.models,refineModelInput.value,refineModelInput);
      refineResult.textContent=r.models.length?"":"사용 가능한 모델이 없습니다.";
      if(r.models.length)void refineReasoning.refresh();
      else refineReasoning.unavailable();
    }catch(e){
      if(request.signal.aborted||!refineModelSelect.isConnected)return;
      updateProviderStatus(refineProvider, { state: "disconnected", label: "연결 확인 실패" });
      refineModelSelect.replaceChildren(new Option("모델을 불러오지 못했습니다",""));
      refineResult.textContent=String(e);
      refineReasoning.unavailable();
    }finally{if(!request.signal.aborted)refineModelSelect.disabled=false;}
  };
  refineProvider.onchange=()=>{const isCodex=refineProvider.value==="openai-codex";document.querySelector<HTMLElement>("#codex-auth")!.hidden=!(isCodex);document.querySelector<HTMLElement>("#refine-generic-fields")!.hidden=isCodex;document.querySelector<HTMLElement>("#import-refine-key")!.hidden=!(["openai","google"].includes(refineProvider.value));refineBaseInput.value=refineProvider.value==="ollama"?"http://127.0.0.1:11434/v1":refineProvider.value==="lmstudio"?"http://127.0.0.1:1234/v1":refineProvider.value==="vllm"?"http://127.0.0.1:8000/v1":"";refineKeyInput.value="";refineModelInput.value="";void refreshRefineModels();};
  refineModelSelect.onchange=()=>{refineModelInput.value=refineModelSelect.value;void refineReasoning.refresh();};
  refineKeyInput.onchange=()=>void refreshRefineModels();
  refineBaseInput.onchange=()=>void refreshRefineModels();document.querySelector<HTMLButtonElement>("#refine-refresh-models")!.onclick=()=>void refreshRefineModels();document.querySelector<HTMLElement>("#refine-generic-fields")!.hidden=refineProvider.value==="openai-codex";document.querySelector<HTMLElement>("#import-refine-key")!.hidden=!(["openai","google"].includes(refineProvider.value));document.querySelector<HTMLElement>("#codex-auth")!.hidden=!(refineProvider.value==="openai-codex");
  document.querySelector<HTMLButtonElement>("#refine-test")!.onclick=async()=>{try{const connection=refineConnection();const r=await api("/settings/test-model",{method:"POST",body:JSON.stringify(refineValues())});if(!refineModelSelect.isConnected||JSON.stringify(connection)!==JSON.stringify(refineConnection()))return;setModelOptions(refineModelSelect,r.models,refineModelInput.value,refineModelInput);refineResult.textContent=r.probe?`실제 ${r.probe==="image"?"이미지":"텍스트"} 요청 성공 · ${r.model}`:"연결 성공";void refineReasoning.refresh();}catch(e){toast(String(e),true)}};
  document.querySelector<HTMLButtonElement>("#import-refine-key")!.onclick=async()=>{try{const updated=await api("/settings/import-api-key",{method:"POST",body:JSON.stringify({purpose:"refine",provider:refineProvider.value,model:refineModelInput.value,base_url:refineBaseInput.value})});Object.assign(s,updated);toast("서버 환경변수의 API 키를 공지 정제 모델 설정에 저장했습니다.");await refreshRefineModels();}catch(e){toast(String(e),true)}};
  refineSave.onclick=async()=>{if(refineProvider.value==="openai-codex"&&!codexAccounts.length){toast("Codex 계정에 먼저 로그인하세요.",true);return;}if(!refineModelInput.value){toast("공지 정제 모델을 선택하세요.",true);return;}try{const updated=await api("/settings",{method:"PUT",body:JSON.stringify({crawl_enabled:s.crawl_enabled,crawl_interval_hours:s.crawl_interval_hours,refine:refineValues()})});Object.assign(s,updated);updateModelSummary("refine-current", s.refine.model, s.refine.provider);toast("공지 LLM 정제 모델 설정을 저장했습니다.");}catch(e){toast(String(e),true)}};
  const schoolEnabled=document.querySelector<HTMLInputElement>("#school-chat-enabled")!;
  const schoolProvider=document.querySelector<HTMLSelectElement>("#school-chat-provider")!;schoolProvider.value=school.provider;
  const schoolModel=document.querySelector<HTMLInputElement>("#school-chat-model")!;
  const schoolModelSelect=document.querySelector<HTMLSelectElement>("#school-chat-model-select")!;
  const schoolBase=document.querySelector<HTMLInputElement>("#school-chat-base-url")!;
  const schoolKey=document.querySelector<HTMLInputElement>("#school-chat-api-key")!;
  const schoolResult=document.querySelector<HTMLElement>("#school-chat-result")!;
  const schoolSave=document.querySelector<HTMLButtonElement>("#school-chat-save")!;
  const schoolConnection=()=>({provider:schoolProvider.value,model:schoolModel.value,base_url:schoolBase.value,api_key:schoolKey.value||null});
  const schoolReasoning=bindModelReasoning("school-chat-reasoning",{
    connection:schoolConnection,saved:()=>s.school_chat,save:schoolSave,
    load:(connection,signal)=>api("/settings/school-chat/reasoning",{method:"POST",body:JSON.stringify(connection),signal}),
  });
  const schoolValues=()=>({...schoolConnection(),enabled:schoolEnabled.checked,reasoning_effort:schoolReasoning.choice});
  let schoolModelsRequest:AbortController|undefined;
  const refreshSchoolModels=async()=>{
    schoolModelsRequest?.abort();
    updateProviderStatus(schoolProvider, { state: "checking", label: "확인 중" });
    schoolReasoning.loading();
    const request=new AbortController();
    schoolModelsRequest=request;
    schoolModelSelect.disabled=true;
    schoolModelSelect.replaceChildren(new Option("모델 목록을 불러오는 중…",""));
    try{
      const r=await api("/settings/models",{method:"POST",body:JSON.stringify({...schoolConnection(),purpose:"school_chat"}),signal:request.signal});
      if(request.signal.aborted||!schoolModelSelect.isConnected)return;
      updateProviderStatus(schoolProvider, { state: "connected", label: "연결됨" });
      setModelOptions(schoolModelSelect,r.models,schoolModel.value,schoolModel);
      schoolResult.textContent=r.models.length?"":"사용 가능한 모델이 없습니다.";
      void schoolReasoning.refresh();
    }catch(e){
      if(request.signal.aborted||!schoolModelSelect.isConnected)return;
      updateProviderStatus(schoolProvider, { state: "disconnected", label: "연결 확인 실패" });
      schoolModelSelect.replaceChildren(new Option("모델을 불러오지 못했습니다",""));
      schoolResult.textContent=String(e);
      schoolReasoning.unavailable();
    }finally{if(!request.signal.aborted)schoolModelSelect.disabled=false;}
  };
  const updateSchoolProvider=()=>{const local=["ollama","lmstudio"].includes(schoolProvider.value);document.querySelector<HTMLElement>("#school-chat-base-wrap")!.hidden=!(local||schoolProvider.value==="vllm");document.querySelector<HTMLElement>("#school-chat-key-wrap")!.hidden=local;document.querySelector<HTMLElement>("#school-chat-import-key")!.hidden=!["openai","google"].includes(schoolProvider.value);};
  schoolProvider.onchange=()=>{schoolBase.value=schoolProvider.value==="ollama"?"http://127.0.0.1:11434/v1":schoolProvider.value==="lmstudio"?"http://127.0.0.1:1234/v1":schoolProvider.value==="vllm"?"http://127.0.0.1:8000/v1":"";schoolKey.value="";schoolModel.value="";updateSchoolProvider();void refreshSchoolModels()};
  schoolModelSelect.onchange=()=>{schoolModel.value=schoolModelSelect.value;void schoolReasoning.refresh();};
  schoolKey.onchange=()=>void refreshSchoolModels();
  schoolBase.onchange=()=>void refreshSchoolModels();
  document.querySelector<HTMLButtonElement>("#school-chat-refresh")!.onclick=()=>void refreshSchoolModels();
  document.querySelector<HTMLButtonElement>("#school-chat-test")!.onclick=()=>void refreshSchoolModels();
  document.querySelector<HTMLButtonElement>("#school-chat-import-key")!.onclick=async()=>{if(!["openai","google"].includes(schoolProvider.value))return;try{const updated=await api("/settings/import-api-key",{method:"POST",body:JSON.stringify({purpose:"school_chat",provider:schoolProvider.value,model:schoolModel.value,base_url:""})});Object.assign(s,updated);toast("학교 API 키를 서버 설정에 저장했습니다.");await refreshSchoolModels();}catch(e){toast(String(e),true)}};
  schoolSave.onclick=async()=>{try{const updated=await api("/settings",{method:"PUT",body:JSON.stringify({crawl_enabled:s.crawl_enabled,crawl_interval_hours:s.crawl_interval_hours,school_chat:schoolValues()})});Object.assign(s,updated);updateModelSummary("school-current", s.school_chat.model, s.school_chat.enabled ? "학생에게 제공 중" : "제공 꺼짐");toast("학교 제공 대화 모델 설정을 저장했습니다.");}catch(e){toast(String(e),true)}};
  updateSchoolProvider();
  const embeddingProvider=document.querySelector<HTMLSelectElement>("#embedding-provider")!;embeddingProvider.value=em.provider;
  const embeddingModel=document.querySelector<HTMLInputElement>("#embedding-model-name")!;const embeddingSelect=document.querySelector<HTMLSelectElement>("#embedding-model-select")!;
  const embeddingBase=document.querySelector<HTMLInputElement>("#embedding-base-url")!;const embeddingKey=document.querySelector<HTMLInputElement>("#embedding-api-key")!;const embeddingDimension=document.querySelector<HTMLSelectElement>("#embedding-dimension")!;const embeddingDimensionCustom=document.querySelector<HTMLInputElement>("#embedding-dimension-custom")!;const embeddingDimensionHelp=document.querySelector<HTMLElement>("#embedding-dimension-help")!;const embeddingChunkSize=document.querySelector<HTMLInputElement>("#embedding-chunk-size")!;const embeddingChunkOverlap=document.querySelector<HTMLInputElement>("#embedding-chunk-overlap")!;const embeddingResult=document.querySelector<HTMLElement>("#embedding-result")!;
  const managedEmbedding=document.querySelector<HTMLElement>("#managed-embedding")!;
  const managedStatus=document.querySelector<HTMLElement>("#managed-embedding-status")!;
  const managedPrepare=document.querySelector<HTMLButtonElement>("#managed-embedding-prepare")!;
  const testEmbedding=document.querySelector<HTMLButtonElement>("#test-embedding")!;
  const replaceEmbedding=document.querySelector<HTMLButtonElement>("#replace-embedding")!;
  let managedPoll=0;
  const updateManagedEmbedding=async(start=false)=>{
    const poll=++managedPoll;
    const managed=embeddingProvider.value==="mlx";
    managedEmbedding.hidden=!managed;
    embeddingBase.disabled=managed;
    embeddingKey.disabled=managed;
    testEmbedding.disabled=managed;
    replaceEmbedding.disabled=managed;
    if(!managed)return;
    managedPrepare.disabled=true;
    try{
      const state=await api("/settings/managed-embedding",start?{method:"POST"}:undefined);
      if(poll!==managedPoll||!managedEmbedding.isConnected)return;
      managedPrepare.hidden=state.installed||!state.available;
      managedPrepare.disabled=state.state==="running";
      updateProviderStatus(embeddingProvider, state.installed ? { state: "connected", label: "설치 완료" }
        : state.state === "running" ? { state: "checking", label: "다운로드 중" }
        : state.available ? { state: "neutral", label: "모델 준비 필요" }
        : { state: "disconnected", label: "사용 불가" });
      managedPrepare.querySelector("span")!.textContent=state.state==="running"?"다운로드 중…":state.state==="failed"?"다시 시도":"BGE-M3 다운로드";
      managedStatus.textContent=!state.available?"이 환경에서는 MLX 임베딩을 사용할 수 없습니다."
        :state.installed?"KNU 임베딩 준비 완료"
        :state.state==="running"?"모델 받는 중 · "+formatBytes(state.downloaded_bytes)+" / "+formatBytes(state.total_bytes)
        :state.error||"모델 준비 필요 · "+formatBytes(state.total_bytes);
      testEmbedding.disabled=!state.installed;
      replaceEmbedding.disabled=!state.installed;
      if(state.state==="running")window.setTimeout(()=>{
        if(poll===managedPoll&&managedEmbedding.isConnected)void updateManagedEmbedding();
      },1000);
    }catch(error){
      if(poll!==managedPoll||!managedEmbedding.isConnected)return;
      managedStatus.textContent=String(error);
      managedPrepare.hidden=false;
      managedPrepare.disabled=false;
    }
  };
  managedPrepare.onclick=()=>void updateManagedEmbedding(true);
  const selectedEmbeddingDimension=()=>Number(embeddingProvider.value==="mlx"?1024:embeddingProvider.value==="ollama"?embeddingDimension.value:embeddingDimensionCustom.value);
  const embeddingValues=()=>({provider:embeddingProvider.value,model:embeddingModel.value,base_url:embeddingBase.value,dimension:selectedEmbeddingDimension(),chunk_size:Number(embeddingChunkSize.value),chunk_overlap:Number(embeddingChunkOverlap.value),api_key:embeddingKey.value||null});
  const dimensionOptions=(nativeDimension:number)=>{const result:number[]=[];for(let value=512;value<nativeDimension;value*=2)result.push(value);result.push(nativeDimension);return [...new Set(result)].filter(value=>value>=1&&value<=nativeDimension).sort((a,b)=>a-b)};
  const refreshEmbeddingDimension=async(useNative=false)=>{
    if(embeddingProvider.value==="mlx"){
      embeddingDimension.hidden=true;
      embeddingDimensionCustom.hidden=true;
      embeddingDimensionHelp.textContent="KNU BGE-M3 · 1024차원";
      return;
    }
    if(embeddingProvider.value!=="ollama"){
      embeddingDimension.hidden=true;
      embeddingDimensionCustom.hidden=false;
      embeddingDimensionHelp.textContent="모델의 출력 차원을 입력하세요.";
      return;
    }
    embeddingDimension.hidden=false;embeddingDimensionCustom.hidden=true;
    if(!embeddingModel.value)return;
    embeddingDimension.disabled=true;
    embeddingDimensionHelp.textContent="Ollama에서 embedding length를 확인하는 중…";
    try{
      const info=await api("/settings/embedding-model-info",{method:"POST",body:JSON.stringify(embeddingValues())});
      if(embeddingProvider.value!=="ollama")return;
      const nativeDimension=Number(info.native_dimension);
      const options=dimensionOptions(nativeDimension);
      const current=Number(embeddingDimension.value||embeddingDimensionCustom.value);
      const selected=!useNative&&options.includes(current)?current:nativeDimension;
      embeddingDimension.innerHTML=options.map(value=>`<option value="${value}">${value}차원${value===nativeDimension?' (Ollama 기본·최대)':''}</option>`).join('');
      embeddingDimension.value=String(selected);embeddingDimensionCustom.value=String(selected);
      embeddingDimensionHelp.textContent=`Ollama 기본·최대 ${nativeDimension}차원`;
    }catch(e){if(embeddingProvider.value==="ollama")embeddingDimensionHelp.textContent=String(e);}
    finally{embeddingDimension.disabled=false;}
  };
  let embeddingModelRequest=0;
  const refreshEmbeddingModels=async(useNative=false)=>{
    const request=++embeddingModelRequest;
    const previousModel=embeddingModel.value;
    const managed = embeddingProvider.value === "mlx";
    if (!managed) updateProviderStatus(embeddingProvider, { state: "checking", label: "확인 중" });
    embeddingSelect.disabled=true;
    embeddingSelect.innerHTML='<option value="">모델 목록을 불러오는 중…</option>';
    try{
      const r=await api("/settings/embedding-models",{method:"POST",body:JSON.stringify(embeddingValues())});
      if(request!==embeddingModelRequest||!embeddingSelect.isConnected)return;
      if (!managed) updateProviderStatus(embeddingProvider, { state: "connected", label: "연결됨" });
      setModelOptions(embeddingSelect,r.models,embeddingModel.value,embeddingModel);
      embeddingResult.textContent=r.models.length?"":"사용 가능한 임베딩 모델이 없습니다.";
      await refreshEmbeddingDimension(useNative||previousModel!==embeddingModel.value);
    }catch(e){
      if(request!==embeddingModelRequest||!embeddingSelect.isConnected)return;
      if (!managed) updateProviderStatus(embeddingProvider, { state: "disconnected", label: "연결 확인 실패" });
      embeddingSelect.innerHTML='<option value="">모델을 불러오지 못했습니다</option>';
      embeddingResult.textContent=String(e);
    }finally{if(request===embeddingModelRequest)embeddingSelect.disabled=false;}
  };
  embeddingKey.onchange=()=>void refreshEmbeddingModels();
  embeddingProvider.onchange=()=>{embeddingBase.value=embeddingProvider.value==="ollama"?"http://127.0.0.1:11434/v1":embeddingProvider.value==="lmstudio"?"http://127.0.0.1:1234/v1":"";embeddingModel.value="";embeddingKey.value="";void updateManagedEmbedding();void refreshEmbeddingModels(true);};embeddingSelect.onchange=()=>{embeddingModel.value=embeddingSelect.value;void refreshEmbeddingDimension(true)};embeddingDimension.onchange=()=>{embeddingDimensionCustom.value=embeddingDimension.value};embeddingBase.onchange=()=>void refreshEmbeddingModels();document.querySelector<HTMLButtonElement>("#refresh-embedding-models")!.onclick=()=>void refreshEmbeddingModels();void updateManagedEmbedding();
  document.querySelector<HTMLButtonElement>("#test-embedding")!.onclick=async()=>{try{const r=await api("/settings/test-embedding",{method:"POST",body:JSON.stringify(embeddingValues())});embeddingResult.textContent=`연결 성공 · ${h(r.dimension)}차원`;}catch(e){toast(String(e),true)}};
  const pollRebuild=async()=>{if(!embeddingResult.isConnected)return;const state=await api("/settings/rebuild-embedding");embeddingResult.textContent=state.state==="running"?`새 데이터셋 생성 중 ${state.completed} / ${state.total}`:state.state==="complete"?"교체 완료 · 이전 데이터셋은 보관됩니다.":state.state==="failed"?`생성 실패 · 기존 모델 유지 · ${state.error}`:"";if(state.state==="running")window.setTimeout(()=>void pollRebuild(),1000);else if(state.state==="complete")void refreshModelSettings();};
  document.querySelector<HTMLButtonElement>("#replace-embedding")!.onclick=async()=>{if(!embeddingModel.value){toast("임베딩 모델을 선택하세요.",true);return;}if(Number(embeddingChunkOverlap.value)>=Number(embeddingChunkSize.value)){toast("청크 중첩은 청크 크기보다 작아야 합니다.",true);return;}const approved=await confirmAction("임베딩 데이터셋 생성 및 교체",`${embeddingModel.value} · 청크 ${embeddingChunkSize.value}자 / 중첩 ${embeddingChunkOverlap.value}자로 전체 데이터셋을 만든 뒤 교체합니다. 생성 중에는 현재 데이터셋으로 계속 검색합니다.`,"생성 시작");if(!approved)return;const button=document.querySelector<HTMLButtonElement>("#replace-embedding")!;button.disabled=true;button.textContent="생성 요청 중…";try{const result=await api("/settings/rebuild-embedding",{method:"POST",body:JSON.stringify(embeddingValues())});toast(result.reused?"보관된 데이터셋으로 즉시 전환했습니다.":"새 청크·임베딩 데이터셋 생성을 시작했습니다.");await refreshModelSettings();}catch(e){button.disabled=false;button.textContent="데이터셋 생성 후 교체";toast(String(e),true)}};if(rebuild.state==="running")void pollRebuild();
  document.querySelectorAll<HTMLButtonElement>("[data-dataset-activate]").forEach(button=>button.onclick=async()=>{try{await api(`/settings/embedding-datasets/${button.dataset.datasetActivate}/activate`,{method:"PUT",body:JSON.stringify({api_key:embeddingKey.value||null})});toast("검색 데이터셋을 전환했습니다.");await refreshModelSettings();}catch(e){toast(String(e),true)}});
  document.querySelectorAll<HTMLButtonElement>("[data-dataset-sync]").forEach(button=>button.onclick=async()=>{try{await api(`/settings/embedding-datasets/${button.dataset.datasetSync}/sync`,{method:"POST",body:JSON.stringify({api_key:embeddingKey.value||null})});toast("데이터셋 동기화를 시작했습니다.");await refreshModelSettings();}catch(e){toast(String(e),true)}});
  document.querySelectorAll<HTMLButtonElement>("[data-dataset-delete]").forEach(button=>button.onclick=async()=>{const approved=await confirmAction("임베딩 데이터셋 삭제",`${button.dataset.datasetName} 임베딩 데이터만 삭제합니다. 원본 공지와 Ollama 모델 파일은 유지됩니다.`,"데이터 삭제");if(!approved)return;const previous=button.textContent;button.disabled=true;button.textContent="삭제 중…";try{const result=await api(`/settings/embedding-datasets/${button.dataset.datasetDelete}`,{method:"DELETE"});toast(`임베딩 청크 ${result.deleted_chunks}개를 삭제했습니다.`);await refreshModelSettings();}catch(e){button.disabled=false;button.textContent=previous;toast(String(e),true)}});
  const rerankerEnabled=document.querySelector<HTMLInputElement>("#reranker-enabled")!;const rerankerModel=document.querySelector<HTMLSelectElement>("#reranker-model")!;const rerankerMaxLength=document.querySelector<HTMLSelectElement>("#reranker-max-length")!;const rerankerState=document.querySelector<HTMLElement>("#reranker-status")!;const rerankerResult=document.querySelector<HTMLElement>("#reranker-result")!;const rerankerDownload=document.querySelector<HTMLButtonElement>("#reranker-download")!;const rerankerDelete=document.querySelector<HTMLButtonElement>("#reranker-delete")!;rerankerMaxLength.value=String(rr.max_length||512);
  const rerankerValues=()=>({enabled:rerankerEnabled.checked,provider:"local",model:rerankerModel.value,max_length:Number(rerankerMaxLength.value)});
  rerankerEnabled.onchange=async()=>{
    const enabled=rerankerEnabled.checked;rerankerEnabled.disabled=true;rerankerResult.textContent="저장 중…";
    try{const state=await api("/settings/reranker",{method:"PUT",body:JSON.stringify({...s.reranker,enabled})});s.reranker={...s.reranker,...state};renderRerankerStatus(state);rerankerResult.textContent=enabled?"리랭커를 켰습니다.":"리랭커를 껐습니다.";}
    catch(e){rerankerEnabled.checked=!enabled;rerankerResult.textContent=String(e);toast(String(e),true);}
    finally{rerankerEnabled.disabled=false;}
  };
  const ocrEnabled = view.querySelector<HTMLInputElement>("#ocr-enabled")!;
  const ocrState = view.querySelector<HTMLElement>("#ocr-status")!;
  const ocrResult = view.querySelector<HTMLElement>("#ocr-result")!;
  const ocrDownload = view.querySelector<HTMLButtonElement>("#ocr-download")!;
  let ocrPoll = 0;
  const renderOcrStatus = (state: DocumentModelStatus) => {
    if (!ocrEnabled.disabled) ocrEnabled.checked = state.enabled;
    const download = state.download;
    const running = download?.state === "running";
    const status = running ? "모델 다운로드 중" : !state.enabled ? "사용 안 함" : state.installed && state.supported ? "사용 가능" : download?.available ? "모델 다운로드 필요" : "실행 환경 확인 필요";
    const size = running ? `${formatBytes(download.downloaded_bytes)} / ${formatBytes(download.total_bytes)}`
      : state.installed ? "모델 설치됨" : download?.available ? formatBytes(download.total_bytes) : "모델 미설치";
    const error = download?.error || (state.enabled && !download?.available ? state.error : null);
    const progress = running && download.total_bytes > 0
      ? `<progress value="${Math.min(download.downloaded_bytes, download.total_bytes)}" max="${download.total_bytes}" aria-label="MinerU Pro 다운로드 진행 상태"></progress>` : "";
    ocrState.innerHTML = `<strong>${status}</strong>${progress}<span>${size}${state.loaded ? " · 현재 작업 처리 중" : ""}</span>${error ? `<small class="error">${h(error)}</small>` : ""}`;
    ocrDownload.hidden = !download?.available || state.installed;
    ocrDownload.disabled = running;
    ocrDownload.querySelector("span")!.textContent = running ? "다운로드 중…" : download?.state === "failed" ? "다시 시도" : "MinerU Pro 다운로드";
  };
  const pollOcrStatus = async (initial?: DocumentModelStatus) => {
    const poll = ++ocrPoll;
    if (!ocrState.isConnected) return;
    const state: DocumentModelStatus | null = initial ?? await api(documentModelPath).catch(() => null);
    if (!state || poll !== ocrPoll || !ocrState.isConnected) return;
    renderOcrStatus(state);
    if (state.download?.state === "running") window.setTimeout(() => {
      if (poll === ocrPoll) void pollOcrStatus();
    }, 1200);
  };
  void pollOcrStatus(documentStatus);
  ocrEnabled.onchange = async () => {
    const enabled = ocrEnabled.checked;
    ocrEnabled.disabled = true;
    ocrResult.textContent = "저장 중…";
    try {
      const state: DocumentModelStatus = await api(documentModelPath, { method: "PUT", body: JSON.stringify({ enabled }) });
      s.document_analysis = { ...s.document_analysis, enabled: state.enabled };
      await pollOcrStatus(state);
      ocrResult.textContent = enabled ? "OCR을 켰습니다." : "OCR을 껐습니다.";
    } catch (error) {
      ocrEnabled.checked = !enabled;
      ocrResult.textContent = String(error);
      toast(String(error), true);
    } finally {
      ocrEnabled.disabled = false;
    }
  };
  ocrDownload.onclick = async () => {
    ocrDownload.disabled = true;
    try {
      ocrResult.textContent = "";
      await pollOcrStatus(await api(`${documentModelPath}/download`, { method: "POST" }));
    } catch (error) {
      ocrDownload.disabled = false;
      ocrResult.textContent = String(error);
    }
  };
  const renderRerankerStatus=(state:any)=>{Object.assign(s.reranker,state);if(!rerankerEnabled.disabled)rerankerEnabled.checked=state.enabled;document.querySelector<HTMLButtonElement>("#reranker-test")!.disabled=!state.enabled;const labels:Record<string,string>={ready:"로컬 리랭커 사용 가능",downloading:"모델 다운로드 중",vector_fallback:"벡터 검색으로 대체 중",disabled:"사용 안 함"};rerankerState.innerHTML=`<strong>${h(labels[state.effective_status]||state.effective_status)}</strong><span>${state.installed?`설치됨 · ${formatBytes(state.bytes)}`:state.download?.state==='running'?`받은 파일 ${formatBytes(state.bytes)}`:'모델 미설치'}</span>${state.download?.error?`<small class="error">${h(state.download.error)}</small>`:''}`;rerankerDownload.hidden=Boolean(state.installed);rerankerDownload.disabled=state.download?.state==='running';rerankerDownload.querySelector("span")!.textContent=state.download?.state==='running'?"다운로드 중…":state.download?.state==='failed'?"다시 시도":"리랭커 다운로드";rerankerDelete.hidden=!state.installed;};renderRerankerStatus(rerankerStatus);
  let rerankerPoll = 0;
  const pollReranker = async () => {
    const poll = ++rerankerPoll;
    if (!rerankerState.isConnected) return;
    const state = await api("/settings/reranker").catch(() => null);
    if (!state || poll !== rerankerPoll || !rerankerState.isConnected) return;
    renderRerankerStatus(state);
    if (state.download?.state === "running") window.setTimeout(() => {
      if (poll === rerankerPoll) void pollReranker();
    }, 1000);
    else if (state.download?.state === "complete") toast("리랭커 모델 다운로드가 완료됐습니다.");
  };
  document.querySelector<HTMLButtonElement>("#reranker-save")!.onclick=async()=>{try{const state=await api("/settings/reranker",{method:"PUT",body:JSON.stringify(rerankerValues())});renderRerankerStatus(state);toast("리랭커 설정을 저장했습니다.");}catch(e){toast(String(e),true)}};
  rerankerDownload.onclick=async()=>{rerankerDownload.disabled=true;try{const state=await api("/settings/reranker/download",{method:"POST",body:JSON.stringify(rerankerValues())});renderRerankerStatus(state);void pollReranker();}catch(e){rerankerDownload.disabled=false;toast(String(e),true)}};
  rerankerDelete.onclick=async()=>{const approved=await confirmAction("리랭커 모델 삭제",`KNU 전용 ${rerankerModel.value} 모델 파일을 삭제합니다. 검색은 벡터 방식으로 계속 동작합니다.`,"모델 삭제");if(!approved)return;try{const state=await api("/settings/reranker/model",{method:"DELETE"});renderRerankerStatus(state);toast("리랭커 모델을 삭제했습니다.");}catch(e){toast(String(e),true)}};
  document.querySelector<HTMLButtonElement>("#reranker-test")!.onclick=async()=>{rerankerResult.textContent="테스트 중…";try{const result=await api("/settings/reranker/test",{method:"POST",body:JSON.stringify(rerankerValues())});rerankerResult.textContent=`정상 동작 · 관련 문장 ${Number(result.scores[0]).toFixed(3)} · 무관 문장 ${Number(result.scores[1]).toFixed(3)}`;renderRerankerStatus(result);}catch(e){rerankerResult.textContent=String(e);toast(String(e),true)}};
  if(rerankerStatus.download?.state==="running")void pollReranker();
  if(refineProvider.isConnected){
    bindModelProvider(refineProvider,{connection:()=>({baseUrl:refineBaseInput.value,apiKey:refineKeyInput.value,model:refineModelInput.value}),watch:[refineBaseInput,refineKeyInput],onChanged:refreshRefineModels});
    bindModelProvider(schoolProvider,{connection:()=>({baseUrl:schoolBase.value,apiKey:schoolKey.value,model:schoolModel.value}),watch:[schoolBase,schoolKey],onChanged:refreshSchoolModels});
    bindModelProvider(embeddingProvider,{connection:()=>({baseUrl:embeddingBase.value,apiKey:embeddingKey.value,model:embeddingModel.value}),watch:[embeddingBase,embeddingKey],onChanged:refreshEmbeddingModels});
  }
  const serverSummary=(value:string)=>{if(!value.trim())return '제공자 기본 주소';try{return new URL(value).host;}catch{return '서버 주소 확인 필요';}};
  const keySummary=(input:HTMLInputElement,stored:boolean)=>input.value?'새 API 키 입력됨':stored?'API 키 저장됨':'API 키 없음';
  bindSettingsPopups(document.querySelector<HTMLElement>('.model-settings')!,{
    'refine-connection':()=>refineProvider.value==="openai-codex"?refineReasoning.selectedLabel:`${serverSummary(refineBaseInput.value)} · ${keySummary(refineKeyInput,s.refine.has_api_key)}`,
    'school-connection':()=>`${serverSummary(schoolBase.value)} · 추론: ${schoolReasoning.selectedLabel||'모델·서버 기본값'}`,
    'embedding-connection':()=>`${serverSummary(embeddingBase.value)} · ${embeddingChunkSize.value}자 / 중첩 ${embeddingChunkOverlap.value}자`,
  });
  const modelRoot = view.querySelector<HTMLElement>('.model-settings')!;
  const modelListRefresh = { embedding: refreshEmbeddingModels, refine: refreshRefineModels, chat: refreshSchoolModels };
  const providerSelects = { embedding: embeddingProvider, refine: refineProvider, chat: schoolProvider };
  const loadedModelTabs = new Set<ModelTab>();
  const showModelTab = (tab: ModelTab) => {
    activeModelTab = tab;
    if (tab === "document" || tab === "reranker") return;
    providerSelects[tab].dispatchEvent(new Event("provider-refresh"));
    if (!loadedModelTabs.has(tab)) {
      loadedModelTabs.add(tab);
      void modelListRefresh[tab]();
    }
  };
  bindModelTabs(modelRoot, showModelTab);
  showModelTab(activeModelTab);
  if (rebuild.state !== "running" && (datasetData.items || []).some((item:any) => item.status === "building")) {
    window.setTimeout(() => { if (modelRoot.isConnected && activeModelTab === "embedding") void refreshModelSettings(); }, 1000);
  }
}
function codexAccountMarkup(items:CodexAccount[]){return items.length?`<div class="account-grid">${items.map(a=>`<div class="account codex-account"><div><strong>${h(a.email||a.label)}</strong><span>${h(a.account_id||'계정 ID 없음')}</span></div><span class="account-status ${a.active?'active':''}">${a.active?'사용 중':'대기'}</span><button data-codex-select="${h(a.id)}" class="ghost" ${a.active?'disabled':''}>선택</button><button data-codex-remove="${h(a.id)}" class="danger">로그아웃</button></div>`).join('')}</div>`:'<div class="empty compact">Codex에 로그인된 계정이 없습니다.</div>'}
function bindCodexAccountButtons(refresh:()=>Promise<unknown>=()=>refreshModelSettings()){document.querySelectorAll<HTMLButtonElement>("[data-codex-select]").forEach(b=>b.onclick=async()=>{await api(`/auth/codex/accounts/${b.dataset.codexSelect}/select`,{method:"PUT"});toast("사용할 Codex 계정을 바꿨습니다.");await refresh()});document.querySelectorAll<HTMLButtonElement>("[data-codex-remove]").forEach(b=>b.onclick=()=>confirmAccountChange(b,{title:"Codex 계정 로그아웃",message:"이 장치의 KNU Server에서 Codex 계정을 로그아웃할까요?\nCodmes나 ChatGPT 계정은 영향받지 않습니다.",label:"로그아웃",pending:"로그아웃 중…",success:"계정을 로그아웃했습니다.",run:()=>api(`/auth/codex/accounts/${encodeURIComponent(b.dataset.codexRemove!)}`,{method:"DELETE"}),refresh}));}
function setModelOptions(select:HTMLSelectElement,models:string[],current:string,input:HTMLInputElement=document.querySelector("#model-name") as HTMLInputElement){select.innerHTML=models.map(x=>`<option value="${h(x)}">${h(x)}</option>`).join('');if(models.includes(current))select.value=current;else if(models.length){select.value=models[0];input.value=models[0];}}
async function startCodexLogin(onAuthenticated:()=>Promise<unknown>=()=>refreshModelSettings()){try{const session=await api("/auth/codex/login",{method:"POST"});await invoke("open_auth_url",{url:session.verification_url});const state=document.querySelector("#login-state")!;state.innerHTML=`<div class="login-code"><div><span>브라우저에 아래 코드를 입력하세요</span><strong>${h(session.user_code)}</strong></div><button id="copy-code" class="ghost">코드 복사</button></div>`;document.querySelector<HTMLButtonElement>("#copy-code")!.onclick=async()=>{await navigator.clipboard.writeText(session.user_code);toast("코드를 복사했습니다.")};codexLoginTimer=window.setInterval(async()=>{try{const r=await api(`/auth/codex/login/${session.id}`);if(r.status==="approved"){clearInterval(codexLoginTimer!);codexLoginTimer=null;toast("Codex 로그인이 완료됐습니다.");await onAuthenticated()}else if(["error","expired","canceled"].includes(r.status)){clearInterval(codexLoginTimer!);codexLoginTimer=null;state.innerHTML=`<p class="error">${h(r.error||'로그인이 완료되지 않았습니다.')}</p>`;}}catch{}},Math.max(3000,session.interval*1000));}catch(e){toast(String(e),true)}}
function crawlQueueRows(run:any){return crawlNoticeRows(run).map((notice,index)=>({...notice,_fallbackOrder:index+1})).sort((a,b)=>Number(a.queue_order||a._fallbackOrder)-Number(b.queue_order||b._fallbackOrder)).map((notice,index)=>({...notice,queue_order:Number(notice.queue_order||index+1)}));}
function queueItemState(notice:any){if(notice.status==='failed')return 'failed';if(['complete','skipped','excluded'].includes(notice.status))return 'complete';if(['processing','ready','refining','stored'].includes(notice.status))return 'active';return 'waiting';}
function queueItemDetail(notice:any){for(const attachment of Object.values(notice.attachments||{}) as any[]){const step=(attachment.substeps||[]).find((value:any)=>value.status==='processing'||value.status==='failed');if(step){const count=Number(step.total)>0?` · ${Number(step.completed||0)} / ${Number(step.total)}`:'';return `${step.label||step.key}${count}`;}}return notice.stage||crawlStatusLabel(notice.status);}
function queueRowMarkup(notice:any,runStatus:string){const state=queueItemState(notice);const labels:Record<string,string>={complete:'완료',active:['stopped','interrupted'].includes(runStatus)?'중단 지점':'처리 중',waiting:'예정',failed:'실패'};return `<button type="button" class="crawl-queue-row ${state}" data-queue-url="${h(notice.url)}"><i>${state==='complete'?'✓':h(notice.queue_order)}</i><span><strong>${h(notice.title||'제목 확인 중')}</strong><small>${h(queueItemDetail(notice))}</small></span><em>${labels[state]}</em></button>`;}
function openQueuedNotice(url:string){crawlQueueOpen=false;expandedProgressNotice=url;if(activeCollectionSection==='data'){const button=[...document.querySelectorAll<HTMLButtonElement>('[data-progress-notice]')].find(value=>value.dataset.progressNotice===url);if(button){if(button.textContent!=='접기')button.click();button.closest('.notice-feed-item')?.scrollIntoView({behavior:'smooth',block:'center'});return;}}void collection('data').then(()=>{const button=[...document.querySelectorAll<HTMLButtonElement>('[data-progress-notice]')].find(value=>value.dataset.progressNotice===url);button?.closest('.notice-feed-item')?.scrollIntoView({behavior:'smooth',block:'center'});});}

async function runHeaderCrawlAction(action:string,button:HTMLButtonElement){
  if(action==='dismiss'){const approved=await confirmAction('현재 작업 종료','이번 수집 대기열만 현황판에서 닫습니다. 완료된 공지와 미완료 체크포인트·다운로드 파일은 유지됩니다.','작업 종료');if(!approved)return;}
  button.disabled=true;const labels:Record<string,[string,string]>={retry:["/crawl/retry","DB에 저장된 미완료 단계부터 이어서 처리합니다."],pause:["/crawl/pause","현재 작업을 일시정지합니다."],resume:["/crawl/resume","공지 수집을 계속합니다."],stop:["/crawl/stop","진행 중인 작업을 취소하고 체크포인트를 보존합니다."],dismiss:["/crawl/dismiss","현재 수집 작업을 닫았습니다. 저장 데이터와 체크포인트는 유지됩니다."]};const [path,message]=labels[action]||[];
  try{if(!path)return;await api(path,{method:"POST"});toast(message);crawlQueueOpen=action!=='dismiss';await collection(activeCollectionSection)}catch(error){button.disabled=false;toast(String(error),true)}
}
function renderManagementSummary(run:any,storage:any,state:any=latestCrawlState){
  run=canonicalCrawlRun(run);
  const singleNotice=Boolean(run?.request?.notice_urls?.length);
  const visibleRun=run?.status==='dismissed'?{}:run;const total=Number(visibleRun?.discovered||0),processed=Number(visibleRun?.processed||0),failed=Number(visibleRun?.failed||0),waiting=Math.max(0,total-processed),percent=total?Math.min(100,Math.round(processed/total*100)):0;
  const sources=Object.values(visibleRun?.sources||{}) as any[];const sourceLabel=sources.map(source=>source.name||source.code).join(', ')||'수집 이력 없음';const context=document.querySelector<HTMLElement>("#header-context");if(!context)return;
  const allRows=crawlQueueRows(visibleRun);
  crawlNotifications??=new CrawlNotifications(runtime.data_root);
  const rows=crawlNotifications.visible(run,allRows);const firstOpen=rows.find(row=>!['complete','skipped','excluded','failed'].includes(row.status));const current=rows.find(row=>queueItemState(row)==='active')||firstOpen;
  const nextRows=current?rows.filter(row=>queueItemState(row)==='waiting'&&row.queue_order>current.queue_order).slice(0,3):[];
  const filtered=rows.filter(row=>crawlQueueFilter==='all'||(crawlQueueFilter==='complete'?queueItemState(row)==='complete':queueItemState(row)!=='complete'));const compactRows=current?[current,...nextRows]:rows.slice(-3);const popoverRows=crawlQueueExpanded?filtered:compactRows;
  const active=Boolean(state?.active),pending=Boolean(state?.pending),paused=Boolean(state?.paused||run.status==='paused'),stopping=Boolean(state?.stop_requested);const canResume=Boolean(!active&&!pending&&rows.length&&(run.resumable||['interrupted','failed','stopped'].includes(run.status)));
  const quiet=!active&&!pending&&rows.length===0;
  const completedCount=rows.filter(row=>queueItemState(row)==='complete').length;
  const controls=canResume?`<button type="button" class="ghost" data-crawl-control="dismiss">현재 작업 종료</button><button type="button" data-crawl-control="retry">${current?`${h(current.queue_order)}번부터 `:''}이어서 수집</button>`:active?`<button type="button" class="ghost" data-crawl-control="${paused?'resume':'pause'}" ${stopping?'disabled':''}>${paused?'수집 계속':'일시정지'}</button><button type="button" class="danger" data-crawl-control="stop" ${stopping?'disabled':''}>${stopping?'중지 중…':'수집 중지'}</button>`:'';
  const closeQueue=()=>{crawlQueueOpen=false;crawlQueueExpanded=false;crawlQueueFilter='all';renderManagementSummary(run,storage,state)};
  context.innerHTML=`<div class="management-summary"><button type="button" id="crawl-queue-toggle" class="header-stat crawl queue-trigger" aria-expanded="${crawlQueueOpen}"><small>${quiet?'수집 알림':`${singleNotice?'개별 공지 수집':'최근 수집'} · ${h(sourceLabel)}`}</small><strong>${quiet?'알림 없음':`${h(total?crawlStatusLabel(run.status):'대기')} · ${h(processed)} / ${h(total)}`} <b>${crawlQueueOpen?'▴':'▾'}</b></strong><span>${quiet?'새 수집 작업이 생기면 표시됩니다.':current?`${['stopped','interrupted'].includes(run.status)?'재개 위치':'현재'} ${h(current.queue_order)}번 · ${h(current.title)}`:`재개 대기 ${h(waiting)} · 실패 ${h(failed)}`}</span>${quiet?'':`<i><b style="width:${percent}%"></b></i>`}</button><article class="header-stat storage"><small>전체 저장</small><strong>${h(storage?.notice_count||0)}건 · ${formatBytes(storage?.bytes)}</strong><span>파일 ${h(storage?.asset_count||0)}개 · DB ${formatBytes(storage?.database_bytes)}</span></article></div>${crawlQueueOpen?`<section class="crawl-queue-popover ${crawlQueueExpanded?'expanded':''}"><div class="crawl-queue-head"><div><strong>${singleNotice?'개별 공지 수집 진행':'전체 수집 진행'}</strong><small>${quiet?'완료된 알림을 모두 확인했습니다.':`${h(processed)} / ${h(total)} · 대기 ${h(waiting)} · 실패 ${h(failed)}`}</small></div><div class="crawl-queue-head-actions"><button type="button" class="queue-clear" title="완료된 수집 알림만 지우기" ${completedCount?'':'disabled'}>모두 지우기</button><button type="button" class="queue-close" aria-label="대기열 닫기">×</button></div></div>${crawlQueueExpanded?`<div class="crawl-queue-filters">${([['all','전체'],['waiting','진행·대기'],['complete','완료']] as const).map(([value,label])=>`<button type="button" data-queue-filter="${value}" class="${crawlQueueFilter===value?'active':''}">${label}</button>`).join('')}</div>`:''}<div class="crawl-queue-list">${popoverRows.length?popoverRows.map(row=>queueRowMarkup(row,run.status)).join(''):'<div class="queue-empty">표시할 수집 알림이 없습니다.</div>'}</div>${!crawlQueueExpanded&&rows.length>compactRows.length?`<button type="button" class="queue-all">전체 대기열 ${h(rows.length)}건 보기</button>`:''}${controls?`<div class="crawl-queue-controls">${controls}</div>`:''}</section>`:''}`;
  context.querySelector<HTMLButtonElement>('.queue-clear')?.addEventListener('click',()=>{const count=crawlNotifications!.clearCompleted(run,allRows);crawlQueueFilter='all';renderManagementSummary(run,storage,state);if(count)toast(`완료된 수집 알림 ${count}개를 지웠습니다.`);});
  context.querySelector<HTMLButtonElement>('#crawl-queue-toggle')!.onclick=()=>{if(crawlQueueOpen)closeQueue();else{crawlQueueOpen=true;renderManagementSummary(run,storage,state)}};context.querySelector<HTMLButtonElement>('.queue-close')?.addEventListener('click',closeQueue);context.querySelector<HTMLButtonElement>('.queue-all')?.addEventListener('click',()=>{crawlQueueExpanded=true;renderManagementSummary(run,storage,state)});context.querySelectorAll<HTMLButtonElement>('[data-queue-filter]').forEach(button=>button.onclick=()=>{crawlQueueFilter=button.dataset.queueFilter as typeof crawlQueueFilter;renderManagementSummary(run,storage,state)});context.querySelectorAll<HTMLButtonElement>('[data-queue-url]').forEach(button=>button.onclick=()=>openQueuedNotice(button.dataset.queueUrl||''));context.querySelectorAll<HTMLButtonElement>('[data-crawl-control]').forEach(button=>button.onclick=()=>void runHeaderCrawlAction(button.dataset.crawlControl||'',button));
}
async function collection(section: CollectionSection = activeCollectionSection) {
  stopViewPolling();
  activeCollectionSection = section;
  const view = document.querySelector<HTMLElement>("#view")!;
  if (section === "accounts") document.querySelector("#header-context")!.innerHTML = "";
  const sections: Record<CollectionSection, [string, () => Promise<void>]> = {
    data: ["공지", () => notices("notice")],
    academic: ["대학생활", () => notices("academic")],
    accounts: ["계정", accounts],
    schema: ["DB 구조", databaseModel],
    crawl: ["수집 설정", crawl],
  };
  try {
    await sections[section][1]();
  } catch (error) {
    if (document.querySelector("main")?.dataset.page !== "management") return;
    view.innerHTML = `<div class="empty error">${h(error)}</div>`;
  }
  if (document.querySelector("main")?.dataset.page !== "management") return;
  const tabs = Object.entries(sections).map(([id, [label]]) =>
    `<button type="button" data-collection-section="${id}" class="${section === id ? "active" : ""}">${label}</button>`);
  view.insertAdjacentHTML("afterbegin", `<div class="section-tabs">${tabs.join("")}</div>`);
  view.querySelectorAll<HTMLButtonElement>("[data-collection-section]").forEach(button => {
    button.onclick = () => void collection(button.dataset.collectionSection as CollectionSection);
  });
  if (section === "accounts" || !runtime.running) return;
  const results = await Promise.all([api("/crawl/status"), api("/notices/storage")]).catch(() => null);
  if (!results || document.querySelector("main")?.dataset.page !== "management") return;
  const [crawlState, storage] = results;
  latestCrawlState = crawlState;
  latestNoticeStorage = storage;
  renderManagementSummary(crawlState.run || {}, storage, crawlState);
}

async function databaseModel(){
  const data=await api("/database/schema");
  const groups=[
    ["content","콘텐츠 도메인","수집 출처, 공지·대학생활 본문, 대상 및 신청 정보"],
    ["search","검색·파일","첨부파일, 청크 및 임베딩 데이터셋"],
    ["operation","수집 운영","크롤링 진행 상태와 자동 추출 검토"],
    ["account","계정·학적","학교 포털로 인증된 사용자 계정과 학적 정보"],
    ["other","기타","인증·시간표·LMS 등 보조 데이터"],
  ];
  const tables:DatabaseTable[]=data.tables||[];
  const tableMarkup=(table:DatabaseTable)=>`<details class="schema-table" ${["source","content","notice","academic_document"].includes(table.name)?'open':''}><summary><span><strong>${h(table.label)}</strong><code>${h(table.name)}</code></span><em>약 ${h(table.row_count)}행 · ${h(table.columns.length)}열</em></summary><p>${h(table.description)}</p><div class="schema-columns">${table.columns.map(column=>`<div class="schema-column ${column.kind||''}"><span>${column.kind?`<b>${column.kind.toUpperCase()}</b>`:''}<code>${h(column.name)}</code></span><span>${h(column.type)}${column.nullable?' · NULL':''}</span><small>${column.references?`→ ${h(column.references)}`:column.default?`기본값 ${h(column.default)}`:''}</small></div>`).join('')}</div></details>`;
  const grouped=groups.map(([key,label,description])=>{const items=tables.filter(table=>table.group===key);return items.length?`<section class="schema-group"><div class="schema-group-head"><div><h3>${label}</h3><p>${description}</p></div><span>${items.length}개 테이블</span></div><div class="schema-grid">${items.map(tableMarkup).join('')}</div></section>`:''}).join('');
  const unlisted=tables.filter(table=>!groups.some(([key])=>key===table.group));
  document.querySelector("#view")!.innerHTML=`<div class="schema-overview"><article><span>현재 모델</span><strong>${h(data.model)}</strong><small>${h(data.storage_rule)}</small></article><article><span>물리 테이블</span><strong>${h(tables.length)}개</strong><small>실행 중인 PostgreSQL 메타데이터 기준</small></article><article><span>FK 관계</span><strong>${h((data.relationships||[]).length)}개</strong><small>삭제 규칙까지 실시간 확인</small></article><article><span>최신 마이그레이션</span><strong>${h(data.latest_migration||'없음')}</strong><small>적용 이력 ${(data.migrations||[]).length}개</small></article></div><article class="schema-notice"><strong>현재 저장 방식</strong><p>공지와 대학생활의 공통 데이터는 <code>content</code>에 저장되고, 유형별 데이터는 <code>notice</code>와 <code>academic_document</code>가 1:1로 연결됩니다. PK는 <code>content_id</code>, <code>notice_id</code>처럼 업무 의미가 드러나는 이름을 사용합니다.</p></article>${grouped}${unlisted.length?`<section class="schema-group"><div class="schema-group-head"><h3>분류되지 않은 테이블</h3></div><div class="schema-grid">${unlisted.map(tableMarkup).join('')}</div></section>`:''}`;
}
function crawlStatusLabel(status:string){return ({pending:"대기",waiting_documents:"첨부 분석 대기",listed:"목록 확인",processing:"상세 처리 중",ready:"LLM 정제 대기",stored:"원본 저장됨",refining:"LLM 정제 중",complete:"완료",complete_with_errors:"일부 실패",failed:"실패",stopped:"중지됨",interrupted:"비정상 종료로 중단됨",dismissed:"작업 종료됨",skipped:"저장됨",excluded:"범위 제외"} as Record<string,string>)[status]||status||"대기";}
type NoticePipelineState="complete"|"active"|"waiting"|"pending"|"failed";
function interruptedNoticeStage(notice:any){const status=String(notice?.status||"pending"),stage=String(notice?.stage||"");if(status==="ready")return "LLM 정제 시작 전 중단";if(status==="refining"){if(stage.includes("임베딩"))return "임베딩 생성에서 중단";if(stage.includes("DB 저장")||stage.includes("저장 중"))return "DB 저장에서 중단";return "LLM 정제에서 중단";}return "상세 페이지·첨부에서 중단";}
function noticePipeline(notice:any,resumeWaiting=false){
  const status=String(notice.status||"pending"),stage=String(notice.stage||"");
  const complete=["complete","skipped"].includes(status);
  let current=1;
  if(status==="ready")current=2;
  else if(status==="refining")current=stage.includes("DB 저장")||stage.includes("저장 중")?4:stage.includes("임베딩")&&!stage.includes("LLM")?3:2;
  else if(status==="failed")current=stage.includes("정제")?2:stage.includes("임베딩")?3:stage.includes("저장")?4:1;
  else if(complete)current=4;
  const labels=["공지 목록 등록","상세 페이지·첨부","LLM 정제","임베딩 생성","DB 저장"];
  const details=[
    "수집 목록에 등록",
    current===1?(resumeWaiting?"첨부파일 하위 단계에서 중단":stage||crawlStatusLabel(status)):"본문·첨부 수집 완료",
    current===2?(resumeWaiting?`${stage||"카테고리·대상·일정·요약 분석"}에서 중단`:stage||"카테고리·대상·일정·요약 분석 중"):current>2?"카테고리·대상·일정·요약 분석 완료":"대기",
    current===3?(resumeWaiting?`${stage||"임베딩 생성"}에서 중단`:stage||"임베딩 생성 중"):current>3?"생성 완료":"대기",
    current===4?(complete?"저장 완료":resumeWaiting?`${stage||"DB 저장"}에서 중단`:stage||"저장 중"):"대기",
  ];
  const states=labels.map((_,index):NoticePipelineState=>{
    if(complete)return "complete";
    if(index<current)return "complete";
    if(index>current)return "pending";
    if(status==="failed")return "failed";
    if(resumeWaiting||status==="pending"||status==="ready")return "waiting";
    return "active";
  });
  const stateLabels:{[key:string]:string}={complete:"완료",active:"진행 중",waiting:"대기",pending:"예정",failed:"실패"};
  return `<ol class="notice-pipeline">${labels.map((label,index)=>`<li class="${states[index]}"><i>${states[index]==="complete"?'✓':index+1}</i><div><strong>${label}</strong><small>${h(details[index])}</small></div><em>${resumeWaiting&&index===current?'중단':stateLabels[states[index]]}</em></li>`).join('')}</ol>`;
}
function attachmentSubsteps(att:any,resumeWaiting=false){const steps=Array.isArray(att.substeps)?att.substeps:[];if(!steps.length)return '';const label=(step:any)=>{let status=step.status==='complete'?'완료':step.status==='processing'?'진행 중':step.status==='failed'?'실패':'시작 전';if(resumeWaiting&&step.status==='processing')status='중단';const count=Number.isFinite(Number(step.total))&&Number(step.total)>0?` · ${Number(step.completed||0)} / ${Number(step.total)}`:'';const cssState=resumeWaiting&&step.status==='processing'?'waiting':step.status||'pending';return `<li class="${h(cssState)}"><i></i><span>${h(step.label||step.key)}</span><small>${h(status)}${h(count)}${step.current?` · ${h(step.current)}`:''}</small></li>`};return `<ol class="attachment-substeps">${steps.map(label).join('')}</ol>`;}
function attachmentSummaryStatus(att:any,resumeWaiting=false){if(!resumeWaiting)return att.stage||crawlStatusLabel(att.status);if(att.status==='complete')return '완료';if(att.status==='failed')return '실패';return '중단';}
function crawlNoticeDetail(notice:any,resumeWaiting=false){const attachments=Object.values(notice.attachments||{}) as any[];const interrupted=resumeWaiting&&!['complete','skipped','failed'].includes(notice.status);const currentStage=interrupted?interruptedNoticeStage(notice):notice.stage||crawlStatusLabel(notice.status);return `<div class="notice-progress-detail"><div class="notice-stage"><span class="status-dot ${h(notice.status)}"></span><div><strong>현재 상태 · ${h(currentStage)}</strong>${interrupted?'<small>아래 체크포인트에서 이어서 수집할 수 있습니다.</small>':''}${notice.error?`<small>${h(notice.error)}</small>`:''}</div></div>${noticePipeline(notice,resumeWaiting)}${attachments.length?`<section class="attachment-progress"><h5>첨부파일 ${attachments.length}개</h5>${attachments.map(att=>`<article class="attachment-item"><div class="attachment-summary"><span class="status-dot ${h(att.status)}"></span><strong>${h(att.name)}</strong><small>${h(attachmentSummaryStatus(att,resumeWaiting))}${att.size?` · ${formatBytes(att.size)}`:''}${att.error?` · ${h(att.error)}`:''}</small></div>${attachmentSubsteps(att,resumeWaiting)}</article>`).join('')}</section>`:'<p class="muted">첨부파일 없음</p>'}</div>`;}
function crawlNoticeRows(run:any,sourceCode=""){run=canonicalCrawlRun(run);return (Object.values(run.notices||{}) as any[]).filter(notice=>!sourceCode||notice.source_code===sourceCode);}
async function notices(sourceKind:"notice"|"academic"="notice"){
  stopViewPolling();
  const isAcademic=sourceKind==='academic',noticeFilterState=noticeFilterStates[sourceKind];
  const activeNoticeSource="";
  const [filters,initialStorage,crawlState]=await Promise.all([api(`/notices/filters?source_kind=${sourceKind}`),api("/notices/storage"),api("/crawl/status")]);let storage=initialStorage;latestCrawlState=crawlState;latestNoticeStorage=initialStorage;
  let currentRun=crawlState.run||{};const sourceMap=new Map<string,string>();filters.sources.forEach((x:any)=>sourceMap.set(x.code,x.name));
  const option=(value:string,label:string)=>`<option value="${h(value)}">${h(label)}</option>`;
  const sourceOptions=isAcademic?option('curriculum','교과과정')+option('guide','안내'):[...sourceMap.entries()].map(([code,name])=>option(code,name)).join('');
  document.querySelector("#view")!.innerHTML=`<article class="panel notice-data-panel"><div class="notice-data-heading"><div><h3>공지 데이터</h3></div><div class="notice-transfer-actions"><button id="export-notices" class="ghost">내보내기</button><button id="import-notices" class="ghost">가져오기</button></div></div><div class="notice-primary-filters"><label><span class="notice-filter-label">공지 구분</span><select id="notice-source">${isAcademic?'':'<option value="">전체 공지</option>'}${sourceOptions}</select></label><label><span class="notice-filter-label">카테고리</span><select id="notice-category"><option value="">전체 카테고리</option>${filters.categories.map((x:string)=>option(x,x)).join('')}</select></label><label class="notice-search-field"><span class="notice-filter-label">검색</span><input id="notice-search" placeholder="제목·본문 검색"/></label><button id="toggle-notice-filters" class="ghost" aria-expanded="false">필터 <span id="notice-filter-count"></span></button></div><div id="notice-advanced-filters" class="notice-advanced-filters" hidden><label class="date-filter">게시 날짜<span class="date-range"><input id="notice-from" type="date" aria-label="시작일"/><i>–</i><input id="notice-to" type="date" aria-label="종료일"/></span></label><label>공지 상태<select id="notice-archive"><option value="all">전체</option><option value="active">현재 공지</option><option value="archived">과거 공지</option></select></label><label>추출 버전<select id="notice-version"><option value="">전체 버전</option>${filters.extraction_versions.map((x:string)=>option(x,x)).join('')}</select></label><button id="reset-notice-filters" class="ghost">필터 초기화</button></div><div id="active-notice-filters" class="active-notice-filters"></div><div class="notice-list-heading"><h3>공지 목록</h3><span id="notice-count"></span></div><div id="notice-list"><div class="loading">불러오는 중…</div></div></article><dialog id="notice-dialog" class="notice-dialog"><div class="notice-dialog-head" id="notice-dialog-drag"><div><strong>공지 데이터</strong></div><div class="notice-dialog-head-actions"><div id="notice-dialog-actions"></div><button type="button" class="ghost" id="close-notice-dialog" aria-label="공지 상세 닫기" title="닫기"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" aria-hidden="true"><path d="m6 6 12 12M18 6 6 18"/></svg></button></div></div><article id="notice-detail" class="detail"><div class="loading">불러오는 중…</div></article><i class="notice-resize-handle n" data-dialog-resize="n" aria-hidden="true"></i><i class="notice-resize-handle e" data-dialog-resize="e" aria-hidden="true"></i><i class="notice-resize-handle s" data-dialog-resize="s" aria-hidden="true"></i><i class="notice-resize-handle w" data-dialog-resize="w" aria-hidden="true"></i><i class="notice-resize-handle nw" data-dialog-resize="nw" aria-hidden="true"></i><i class="notice-resize-handle ne" data-dialog-resize="ne" aria-hidden="true"></i><i class="notice-resize-handle sw" data-dialog-resize="sw" aria-hidden="true"></i><i class="notice-resize-handle se" data-dialog-resize="se" aria-hidden="true"></i></dialog>`;
  const primaryFilters=document.querySelector<HTMLElement>('.notice-primary-filters')!;
  const cards=document.createElement('div');cards.className='notice-card-filters';primaryFilters.before(cards);
  const cardsChanged=()=>{listSync?.updateScope();void load(1,false).catch(error=>toast(String(error),true));};
  const cardFilters=isAcademic
    ?mountAcademicCardFilters(cards,academicCardState,filters.sources,cardsChanged)
    :mountNoticeCardFilters(cards,noticeCardState,filters.sources,filters.categories,cardsChanged);
  document.querySelector('#notice-source')!.closest('label')!.hidden=true;
  document.querySelector('#notice-category')!.closest('label')!.hidden=true;
  document.querySelector<HTMLElement>(".notice-data-heading h3")!.textContent=isAcademic?'대학생활':'공지';document.querySelector<HTMLElement>(".notice-primary-filters label .notice-filter-label")!.textContent=isAcademic?'문서 구분':'공지 구분';document.querySelector<HTMLElement>(".notice-list-heading h3")!.textContent=isAcademic?'대학생활 문서':'공지 목록';document.querySelector<HTMLElement>(".notice-dialog-head strong")!.textContent=isAcademic?'대학생활 문서':'공지';
  const exportButton=document.querySelector<HTMLButtonElement>("#export-notices")!;
  const importButton=document.querySelector<HTMLButtonElement>("#import-notices")!;
  const syncListButton=isAcademic?null:document.createElement("button");
  if(syncListButton){
    syncListButton.id="sync-notice-list";
    syncListButton.className="ghost";
    syncListButton.textContent="공지목록 동기화";
    exportButton.before(syncListButton);
  }

  exportButton.onclick=async()=>{exportButton.disabled=true;exportButton.textContent="내보내는 중…";try{const result=await invoke<NoticeTransferResult|null>("export_notice_data");if(result)toast(`공지 ${result.notices}건을 내보냈습니다.`);}catch(error){toast(String(error),true)}finally{exportButton.disabled=false;exportButton.textContent="내보내기"}};
  importButton.onclick=async()=>{const approved=await confirmAction("공지 데이터 가져오기","현재 장치의 공지 데이터와 첨부파일을 백업 파일 내용으로 교체합니다. 사용자 계정·인증·서버 설정은 바뀌지 않으며, 기존 공지는 자동 안전 백업됩니다.","가져오기");if(!approved)return;importButton.disabled=true;importButton.textContent="가져오는 중…";try{const result=await invoke<NoticeTransferResult|null>("import_notice_data");if(result){toast(`공지 ${result.notices}건을 가져왔습니다.${result.safetyBackup?' 기존 데이터도 안전 백업했습니다.':''}`);await collection("data")}}catch(error){toast(String(error),true)}finally{if(document.body.contains(importButton)){importButton.disabled=false;importButton.textContent="가져오기"}}};
  const sourceSelect=document.querySelector<HTMLSelectElement>("#notice-source")!;sourceSelect.value=isAcademic?academicCardState.documentType:activeNoticeSource;const sortLabel=document.createElement("label");sortLabel.innerHTML='<span class="notice-filter-label">정렬</span><select id="notice-sort"><option value="posted_desc">게시일 · 최신순</option><option value="posted_asc">게시일 · 과거순</option><option value="collected_desc">수집일 · 최신순</option><option value="collected_asc">수집일 · 과거순</option></select>';document.querySelector("#toggle-notice-filters")!.before(sortLabel);const sortSelect=sortLabel.querySelector<HTMLSelectElement>("#notice-sort")!;sortSelect.value=noticeFilterState.sort;
  const noticeSearch=mountNoticeSearch(document.querySelector<HTMLElement>('.notice-data-panel')!,sortSelect,()=>{
    clearTimeout(timer);void load(1,false).catch(error=>toast(String(error),true));
  },{label:isAcademic?'대학생활':'공지'});
  const ids=['notice-category','notice-from','notice-to','notice-archive','notice-version','notice-search'] as const;
  const inputs=Object.fromEntries(ids.map(id=>[id,document.querySelector<HTMLInputElement|HTMLSelectElement>(`#${id}`)!])) as Record<typeof ids[number],HTMLInputElement|HTMLSelectElement>;
  inputs['notice-category'].value=noticeFilterState.category;inputs['notice-from'].value=noticeFilterState.from;inputs['notice-to'].value=noticeFilterState.to;inputs['notice-archive'].value=noticeFilterState.archive;inputs['notice-version'].value=noticeFilterState.version;inputs['notice-search'].value=noticeFilterState.search;
  const syncFilterState=()=>{noticeFilterState.category="";noticeFilterState.from=inputs['notice-from'].value;noticeFilterState.to=inputs['notice-to'].value;noticeFilterState.archive=inputs['notice-archive'].value;noticeFilterState.version=inputs['notice-version'].value;noticeFilterState.search=inputs['notice-search'].value;noticeFilterState.sort=sortSelect.value;};
  let storedResult:{total:number;items:Notice[]}={total:0,items:[]};let registryResult:{total:number;items:NoticeRegistryItem[]}={total:0,items:[]};let feedTotal=0;
  const pendingClicks=new Set<string>();
  let academicGroups:AcademicGroup[]=[];let academicStoredTotal=0;
  const selection=isAcademic?null:mountNoticeSelection(document.querySelector<HTMLElement>('.notice-data-panel')!,{
    confirm:confirmAction,remove:id=>api(`/notices/${id}`,{method:'DELETE'}),
    collect:items=>submitNoticeDownload('/notices/collect-batch',{items}),
    refresh:async()=>{const dialog=document.querySelector<HTMLDialogElement>('#notice-dialog');if(dialog?.open){noticeDetailRequest++;dialog.close();}await refreshProgress();await updateStorage();},notify:toast,
  });
  const storedRow=(n:Notice)=>`<article class="notice-feed-item stored"><div class="notice-feed-title">${selection?.checkbox(n)||''}<div class="notice-row-content"><button class="text-link" data-notice="${n.id}"><strong>${h(n.title)}</strong></button><span>${h(n.source)} · ${h(n.posted_at||'날짜 없음')} · ${h(n.category)} · ${formatBytes(n.storage_bytes)}</span></div>${storedNoticeActions(n.id,n.title)}</div></article>`;
  const isResumeWaiting=()=>['stopped','interrupted','dismissed'].includes(currentRun.status);
  const registryRow=(n:NoticeRegistryItem,progress?:any)=>{
    if(n.status==='discovered'&&progress?.status==='complete')progress=undefined;
    const collectionScope=n.collection_scope||(n.collectable===false&&isAcademic?'source':'notice');
    const sourceRun=currentRun.sources?.[n.source_code];
    const sourceBusy=collectionScope==='source'&&(latestCrawlState.active||latestCrawlState.pending)&&sourceRun&&!['complete','failed','stopped'].includes(sourceRun.status);
    const state=pendingClicks.has(n.url)||sourceBusy?'busy':progress?.status==='pending'&&(latestCrawlState.active||latestCrawlState.pending)?'waiting':n.status==='failed'||progress?.status==='failed'||['failed','paused'].includes(n.analysis_state||'')?'retry':n.analysis_state?'busy':collectionState(false,n.status==='failed'?'failed':progress?.status||n.status,progress?currentRun.status:'',!!(latestCrawlState.active||latestCrawlState.pending));
    const title=isAcademic&&collectionScope==='source'
      ?`<button type="button" class="text-link" data-academic-source="${h(n.source_code)}"><strong>${h(n.title)}</strong></button>`
      :noticeTitle(n.title||'제목 확인 중',n.url);
    return `<article class="notice-feed-item collecting ${h(n.status)}"><div class="notice-feed-title">${selection?.checkbox(n)||''}<div class="notice-row-content">${title}<span>${h(n.source)}${n.posted_at?` · ${h(n.posted_at)}`:''}</span></div><span data-collect-url="${h(n.url)}" data-collect-source="${h(n.source_code)}" data-collect-scope="${collectionScope}">${n.collectable===false&&collectionScope!=='source'?noticeAction('download','소스 단위 수집을 이용하세요').replace('<button ', '<button disabled '):noticeAction(state,state==='busy'?(progress?.stage||n.stage||'수집 대기'):collectionScope==='source'?'이 자료 수집':'',collectionStep(progress?.status||n.status,progress?.stage||n.stage||''))}</span></div>${progress?`<div class="notice-feed-progress"><button class="text-link" data-progress-notice="${h(n.url)}">${expandedProgressNotice===n.url?'접기':'처리 상세'}</button></div>${expandedProgressNotice===n.url?crawlNoticeDetail(progress,isResumeWaiting()):''}`:''}</article>`;
  };
  const renderFilterMeta=()=>{const filters:[string,string][]=[];if(noticeFilterState.from||noticeFilterState.to)filters.push(['date',`날짜 ${noticeFilterState.from||'처음'}–${noticeFilterState.to||'현재'}`]);if(noticeFilterState.archive!=='all')filters.push(['archive',noticeFilterState.archive==='active'?'현재 공지':'과거 공지']);if(noticeFilterState.version)filters.push(['version',`추출 ${noticeFilterState.version}`]);const count=document.querySelector("#notice-filter-count")!;count.textContent=filters.length?String(filters.length):'';const box=document.querySelector("#active-notice-filters")!;box.innerHTML=filters.map(([key,label])=>`<button class="filter-chip" data-clear-filter="${key}">${h(label)} ×</button>`).join('');box.querySelectorAll<HTMLButtonElement>("[data-clear-filter]").forEach(button=>button.onclick=()=>{const key=button.dataset.clearFilter;if(key==='date'){inputs['notice-from'].value='';inputs['notice-to'].value=''}else if(key==='archive')inputs['notice-archive'].value='all';else if(key==='version')inputs['notice-version'].value='';void load()})};
  const onAcademicCollectionChange=async()=>{
    await refreshProgress();
    if(primaryFilters.isConnected)await updateStorage();
  };
  const renderList=()=>{selection?.setPage([...registryResult.items,...storedResult.items]);const runByUrl=new Map(crawlNoticeRows(currentRun,activeNoticeSource).map(item=>[item.url,item]));const totalPages=Math.max(1,Math.ceil(feedTotal/noticePageSize));const pageNumbers=[...new Set([1,noticePage-2,noticePage-1,noticePage,noticePage+1,noticePage+2,totalPages].filter(page=>page>=1&&page<=totalPages))].sort((a,b)=>a-b);document.querySelector("#notice-count")!.textContent=`${isAcademic?`전체 ${feedTotal.toLocaleString()}개 자료 · 저장 문서 ${academicStoredTotal.toLocaleString()}개`:`전체 ${feedTotal.toLocaleString()}건`} · ${noticePage.toLocaleString()} / ${totalPages.toLocaleString()}페이지`;renderManagementSummary(currentRun,storage);renderFilterMeta();const box=document.querySelector("#notice-list")!;const rows=isAcademic?academicGroups.map(group=>academicGroupMarkup(group,storedRow,item=>registryRow(item,runByUrl.get(item.url)))).join(''):[...registryResult.items.map(item=>registryRow(item,runByUrl.get(item.url))),...storedResult.items.map(storedRow)].join('');const pageButtons=totalPages>1?`<nav class="notice-pagination" aria-label="공지 페이지"><button class="ghost" data-notice-page="1" ${noticePage===1?'disabled':''}>처음</button><button class="ghost" data-notice-page="${Math.max(1,noticePage-1)}" ${noticePage===1?'disabled':''}>이전</button>${pageNumbers.map((page,index)=>`${index&&page-pageNumbers[index-1]>1?'<span>…</span>':''}<button class="${page===noticePage?'selected':'ghost'}" data-notice-page="${page}">${page.toLocaleString()}</button>`).join('')}<button class="ghost" data-notice-page="${Math.min(totalPages,noticePage+1)}" ${noticePage===totalPages?'disabled':''}>다음</button><button class="ghost" data-notice-page="${totalPages}" ${noticePage===totalPages?'disabled':''}>마지막</button></nav>`:'';box.innerHTML=rows?`${rows}${pageButtons}`:`<div class="empty compact">조건에 맞는 ${isAcademic?'문서':'공지'}가 없습니다.</div>`;selection?.bind();if(isAcademic){
    bindAcademicDetails(box,(code,title)=>void showCurriculum(code,title,onAcademicCollectionChange));
    const sources=new Map(registryResult.items.map(item=>[item.source_code,item]));
    box.querySelectorAll<HTMLButtonElement>('[data-academic-source]').forEach(button=>{
      button.onclick=()=>{
        const source=sources.get(button.dataset.academicSource||'');
        if(source)showUncollectedAcademicSource(source,onAcademicCollectionChange);
      };
    });
  }
  if(isAcademic)bindAcademicDeletes(box,{confirm:title=>confirmNoticeDeletion(`${title} · 모든 학년도`),remove:code=>api(`/notices/curriculum/${encodeURIComponent(code)}`,{method:'DELETE'}),changed:async()=>{toast('교과과정 전체 저장 데이터를 삭제했습니다.');await refreshProgress();await updateStorage()},error:error=>toast(String(error),true)});box.querySelectorAll<HTMLButtonElement>("[data-notice]").forEach(button=>button.onclick=()=>showNotice(Number(button.dataset.notice),undefined,isAcademic?onAcademicCollectionChange:undefined));box.querySelectorAll<HTMLButtonElement>("[data-progress-notice]").forEach(button=>button.onclick=()=>{expandedProgressNotice=expandedProgressNotice===button.dataset.progressNotice?"":button.dataset.progressNotice||"";renderList()});bindNoticeOriginals(box,url=>void openExternal(url));bindNoticeDeletes(box,{confirm:confirmNoticeDeletion,remove:id=>api(`/notices/${id}`,{method:'DELETE'}),changed:async()=>{toast('저장 데이터를 삭제했습니다.');await refreshProgress();await updateStorage()},error:error=>toast(String(error),true)});bindNoticeDownloads(box,{pending:pendingClicks,changed:renderList,collect:async(url,source,scope)=>{const result=scope==='source'?await api('/crawl/run',{method:'POST',body:JSON.stringify({source_codes:[source]})}):await submitNoticeDownload('/notices/collect',{url,source_code:source});if(scope!=='source')toast(result.already_stored?'이미 저장된 공지입니다.':result.already_queued_urls?.length?'이미 대기 중이거나 수집 중인 공지입니다.':'다운로드 대기열에 추가했습니다.');await refreshProgress()},error:error=>toast(String(error),true)});box.querySelectorAll<HTMLButtonElement>("[data-notice-page]").forEach(button=>button.onclick=()=>void load(Number(button.dataset.noticePage)));};
  let loadRequest=0;
  const load=async(page=1,scroll=true)=>{const ticket=++loadRequest;syncFilterState();const params=new URLSearchParams({limit:String(noticePageSize),offset:String((page-1)*noticePageSize),q:noticeFilterState.search,source_code:activeNoticeSource,category:isAcademic?"":noticeFilterState.category,archive:noticeFilterState.archive,extraction_version:noticeFilterState.version,sort:noticeFilterState.sort,source_kind:sourceKind});cardFilters.apply(params);if(noticeFilterState.from)params.set('date_from',noticeFilterState.from);if(noticeFilterState.to)params.set('date_to',noticeFilterState.to);const scopeParams=new URLSearchParams(params);scopeParams.delete('offset');scopeParams.delete('limit');selection?.setScope(scopeParams.toString());const feed=isAcademic?await loadAcademicPage(api,params,page,noticePageSize):await api(`/notices/feed?${params}`);if(ticket!==loadRequest||!primaryFilters.isConnected)return;if(isAcademic){academicGroups=feed.groups;academicStoredTotal=feed.stored_total;page=feed.page;}if(!isAcademic&&page>Math.max(1,Math.ceil(feed.total/noticePageSize))){await load(Math.max(1,Math.ceil(feed.total/noticePageSize)),scroll);return;}feedTotal=feed.total;storedResult={total:feed.total,items:feed.items.filter((item:any)=>item.kind==='stored')};registryResult={total:feed.total,items:feed.items.filter((item:any)=>item.kind==='registry')};noticePage=page;renderList();if(scroll)document.querySelector(".notice-list-heading")?.scrollIntoView({behavior:"smooth",block:"start"});};
  const updateStorage=async()=>{storage=await api("/notices/storage");latestNoticeStorage=storage;renderManagementSummary(currentRun,storage,latestCrawlState);};

  let timer:number;Object.values(inputs).forEach(input=>{input.onchange=()=>void load()});sortSelect.onchange=()=>void load();inputs['notice-search'].oninput=()=>{clearTimeout(timer);timer=window.setTimeout(()=>void load(),250)};
  document.querySelector<HTMLButtonElement>("#reset-notice-filters")!.onclick=()=>{Object.assign(noticeFilterState,{category:"",from:"",to:"",archive:"all",version:"",search:"",sort:"posted_desc"});inputs['notice-category'].value="";inputs['notice-from'].value="";inputs['notice-to'].value="";inputs['notice-archive'].value="all";inputs['notice-version'].value="";inputs['notice-search'].value="";sortSelect.value="posted_desc";noticeSearch?.updateSort();cardFilters.reset();listSync?.updateScope();void load()};
  const advancedFilters=document.querySelector<HTMLElement>("#notice-advanced-filters")!;const filterToggle=document.querySelector<HTMLButtonElement>("#toggle-notice-filters")!;filterToggle.onclick=()=>{advancedFilters.hidden=!advancedFilters.hidden;filterToggle.setAttribute('aria-expanded',String(!advancedFilters.hidden))};
  const noticeDialog=document.querySelector<HTMLDialogElement>("#notice-dialog")!;const dragHandle=document.querySelector<HTMLElement>("#notice-dialog-drag")!;const closeNoticeDialog=()=>noticeDialog.close();document.querySelector<HTMLButtonElement>("#close-notice-dialog")!.onclick=closeNoticeDialog;noticeDialog.onclose=()=>{noticeDetailRequest+=1;releaseTableFit()};enableCornerResize(noticeDialog);let drag:{pointerId:number;offsetX:number;offsetY:number}|null=null;dragHandle.onpointerdown=event=>{if((event.target as HTMLElement).closest('button'))return;const rect=noticeDialog.getBoundingClientRect();drag={pointerId:event.pointerId,offsetX:event.clientX-rect.left,offsetY:event.clientY-rect.top};dragHandle.setPointerCapture(event.pointerId);noticeDialog.classList.add('dragging')};dragHandle.onpointermove=event=>{if(!drag||drag.pointerId!==event.pointerId)return;const left=Math.max(0,Math.min(window.innerWidth-noticeDialog.offsetWidth,event.clientX-drag.offsetX));const top=Math.max(0,Math.min(window.innerHeight-60,event.clientY-drag.offsetY));noticeDialog.style.left=`${left}px`;noticeDialog.style.top=`${top}px`;noticeDialog.style.right='auto';noticeDialog.style.bottom='auto'};const finishDrag=(event:PointerEvent)=>{if(!drag||drag.pointerId!==event.pointerId)return;drag=null;noticeDialog.classList.remove('dragging')};dragHandle.onpointerup=finishDrag;dragHandle.onpointercancel=finishDrag;
  const listSync=syncListButton?mountListSync({container:document.querySelector<HTMLElement>(".notice-data-panel")!,button:syncListButton,sourceKind,
    getSources:()=>cardFilters.sourceCodes(),api,onProgress:()=>load(noticePage,false),onError:message=>toast(message,true)}):null;
  await load();
  let progressSignature=JSON.stringify(currentRun);let savedCount=Number(currentRun.saved||0);
  const refreshProgress=async()=>{try{const next=await api("/crawl/status");if(!primaryFilters.isConnected)return;latestCrawlState=next;currentRun=next.run||{};const signature=JSON.stringify(currentRun);if(signature!==progressSignature){progressSignature=signature;}await load(noticePage,false);const nextSaved=Number(currentRun.saved||0);if(nextSaved!==savedCount){savedCount=nextSaved;await Promise.all([updateStorage(),load(noticePage,false)])}if(next.active||next.pending||currentRun.status==='waiting_documents'||registryResult.items.some(n=>n.analysis_state&&!['failed','paused'].includes(n.analysis_state)))pollView(()=>void refreshProgress(),1000)}catch{if(primaryFilters.isConnected)pollView(()=>void refreshProgress(),2000)}};
  if(crawlState.active||crawlState.pending||currentRun.status==='waiting_documents'||registryResult.items.some(n=>n.analysis_state&&!['failed','paused'].includes(n.analysis_state)))pollView(()=>void refreshProgress(),1000);
}
const documentInternalKinds=new Set(["attachment_hwp_structure","attachment_hwp_markdown","attachment_hwp_validation","attachment_hwp_image","attachment_hwp_binary","attachment_document_image","inline_image"]);
function attachmentMarkup(asset:Asset){const visual=asset.extra?.visualAnalysis;const warnings=Array.isArray(visual?.warnings)?visual.warnings:[];return `<details class="notice-attachment"><summary>${h(asset.filename||asset.kind)}</summary>${visual?`<p class="muted">그림 분석 ${visual.status==='blocked'?'원문 추출 보류':'검토 필요'}${visual.notice?` · ${h(visual.notice)}`:''}</p>${warnings.map((warning:unknown)=>`<p class="muted">${h(warning)}</p>`).join('')}`:''}${attachmentTextMarkup(asset)}${asset.source_url?`<button class="text-link" data-external-url="${h(asset.source_url)}">첨부 원본 열기</button>`:''}</details>`;}
function qualityMarkup(asset:Asset|undefined){if(!asset)return '<p class="muted">구조·품질 정보 없음</p>';try{const value=JSON.parse(asset.extracted_text||'{}');return `<dl class="quality-grid"><dt>판정</dt><dd>${h(value.status||'없음')}</dd><dt>품질 점수</dt><dd>${value.score==null?'없음':h(Math.round(Number(value.score)*1000)/10+'%')}</dd><dt>본문 일치도</dt><dd>${value.textTokenF1==null?'없음':h(Math.round(Number(value.textTokenF1)*1000)/10+'%')}</dd><dt>표</dt><dd>${h(value.tableCount??0)}개 · 셀 ${h(value.tableCellCount??0)}개</dd></dl>`;}catch{return `<pre>${h(asset.extracted_text||'품질 정보 없음')}</pre>`;}}
function documentAnalysisMarkup(assets:Asset[]){if(!assets.length)return '';const structure=assets.find(a=>a.kind==="attachment_hwp_structure");const markdown=assets.some(a=>a.kind==="attachment_hwp_markdown");const validation=assets.some(a=>a.kind==="attachment_hwp_validation");const images=assets.filter(a=>a.kind==="attachment_hwp_image"||a.kind==="attachment_document_image"||a.kind==="inline_image").sort((a,b)=>Number(a.extra?.figure?.number??999)-Number(b.extra?.figure?.number??999));const binaries=assets.filter(a=>a.kind==="attachment_hwp_binary");return `<details class="processing-results"><summary>본문·문서 그림 처리 상세 · 내부 파일 ${assets.length}개</summary><p class="muted">그림 원본과 이미지 OCR 상태를 확인할 수 있습니다.</p>${structure?qualityMarkup(structure):''}${structure?`<div class="process-flags"><span>${markdown?'✓':'—'} 검색용 Markdown</span><span>${validation?'✓':'—'} HWPX 교차 검증</span></div>`:''}${images.length?`<h4>본문·문서 그림 ${images.length}개</h4><div class="asset-images">${images.map(a=>{const figure=a.extra?.figure;const label=figure?.label||a.filename||'문서 내부 이미지';return `<figure><div class="asset-preview"><span>미리보기 불러오는 중…</span><img data-asset-preview="${a.id}" alt="${h(label)}"/></div><figcaption><strong>${h(label)} · ${h(a.filename)}</strong>${imageOcrStatusMarkup(a)}${figure?.context?`<details class="image-context"><summary>문서 내 위치</summary><span>${h(figure.context)}</span></details>`:''}</figcaption></figure>`}).join('')}</div>`:''}${binaries.length?`<p class="muted">기타 내부 바이너리 ${binaries.length}개</p>`:''}</details>`;}
async function loadAssetPreviews(){await Promise.all([...document.querySelectorAll<HTMLImageElement>("[data-asset-preview]")].map(async img=>{const preview=img.parentElement;const message=preview?.querySelector<HTMLElement>("span");const fail=()=>{img.alt="이미지 미리보기를 불러오지 못했습니다.";if(message)message.textContent="미리보기를 불러오지 못했습니다.";preview?.classList.remove("loaded");preview?.classList.add("failed")};try{const result=await api(`/assets/${encodeURIComponent(img.dataset.assetPreview||'')}/preview`);img.onload=()=>{preview?.classList.remove("failed");preview?.classList.add("loaded")};img.onerror=fail;img.src=result.data_url;if(img.complete){if(img.naturalWidth)preview?.classList.add("loaded");else fail()}}catch{fail()}}));}
async function confirmNoticeDeletion(title:string){return confirmAction('저장 데이터 삭제',`「${title}」의 본문·첨부 원본·그림·임베딩·수정 데이터를 삭제합니다. 목록과 원문 링크는 남으며 다시 수집할 수 있습니다.`,'삭제');}
function bindAcademicSourceCollection(button:HTMLButtonElement,sourceCode:string,onChange:()=>Promise<void>){
  button.onclick=async()=>{
    button.disabled=true;
    try{
      await api('/crawl/run',{method:'POST',body:JSON.stringify({source_codes:[sourceCode]})});
    }catch(error){
      toast(String(error),true);
      button.disabled=false;
      return;
    }
    if(button.isConnected)button.closest('dialog')?.close();
    toast('수집을 요청했습니다.');
    await onChange().catch(error=>toast(String(error),true));
  };
}

function showUncollectedAcademicSource(source:NoticeRegistryItem,onChange:()=>Promise<void>){
  const dialog=document.querySelector<HTMLDialogElement>("#notice-dialog");
  const el=document.querySelector<HTMLElement>("#notice-detail");
  if(!dialog||!el)return;
  noticeDetailRequest++;
  releaseTableFit();
  document.querySelector("#notice-dialog-actions")?.replaceChildren();
  el.innerHTML=`<h2>${h(source.title)}</h2><div class="curriculum-source-actions">
    <button type="button" class="ghost" id="open-academic-source">학교 원문 열기</button>
    <button type="button" class="ghost" id="collect-academic-source">수집</button>
  </div><p class="muted">저장된 문서가 없습니다.</p>`;
  el.querySelector<HTMLButtonElement>('#open-academic-source')!.onclick=()=>void openExternal(source.url);
  bindAcademicSourceCollection(el.querySelector<HTMLButtonElement>('#collect-academic-source')!,source.source_code,onChange);
  if(!dialog.open)dialog.show();
}

async function showCurriculum(sourceCode:string,title:string,onChange?:()=>Promise<void>){
  const dialog=document.querySelector<HTMLDialogElement>("#notice-dialog"),el=document.querySelector<HTMLElement>("#notice-detail");
  if(!dialog||!el)return;
  const request=++noticeDetailRequest;releaseTableFit();document.querySelector("#notice-dialog-actions")?.replaceChildren();el.innerHTML='<div class="loading">학년도별 문서를 불러오는 중…</div>';if(!dialog.open)dialog.show();
  try{const detail=await loadCurriculumDetail(api,sourceCode,title);if(request!==noticeDetailRequest||document.querySelector('#notice-detail')!==el)return;
    if(!detail.documents.length){el.innerHTML='<div class="empty">저장된 학년도 문서가 없습니다.</div>';return;}
    await showNotice(detail.documents[0].id,detail,onChange);
  }catch(error){if(request===noticeDetailRequest)el.innerHTML=`<div class="empty error">${h(error)}</div>`;}
}
async function showNotice(id:number,curriculum?:CurriculumDetail,onChange?:()=>Promise<void>){const dialog=document.querySelector<HTMLDialogElement>("#notice-dialog");const el=document.querySelector<HTMLElement>("#notice-detail");if(!dialog||!el)return;const request=++noticeDetailRequest;releaseTableFit();document.querySelector("#notice-dialog-actions")?.replaceChildren();el.innerHTML='<div class="loading">공지 데이터를 불러오는 중…</div>';if(!dialog.open)dialog.show();try{const n=await api(`/notices/${id}`);if(request!==noticeDetailRequest||document.querySelector("#notice-detail")!==el)return;const assets:Asset[]=n.assets||[];const attachments=assets.filter(a=>!documentInternalKinds.has(a.kind)&&(!curriculum||a.kind!=='attachment_pdf'));const internal=assets.filter(a=>documentInternalKinds.has(a.kind));
  const guideSource=n.document_type==='academic'&&n.collection_scope==='source'&&onChange?n.source_code:null;
  el.innerHTML=`<span class="eyebrow">${h(n.source)} · ${h(n.category)}</span><h2>${h(curriculum?.title||n.title)}</h2>${curriculum?curriculumDetailMarkup(curriculum,id):guideSource?'<div class="curriculum-source-actions"><button type="button" class="ghost" id="collect-academic-source">수집·갱신</button></div>':''}<div class="metadata">${n.document_type==='notice'?`<span>게시 ${h(n.posted_at||'날짜 없음')}</span>`:''}<span>추출 버전 ${h(n.extraction_version||'없음')}</span><span>임베딩 모델 ${h((n.embedding_models||[]).join(', ')||'없음')}</span><span>용량 ${formatBytes(n.storage_bytes)}</span><button id="open-original" class="text-link">원문</button></div>${n.document_type==='notice'?noticeMetadataMarkup(n):''}<h3>저장된 본문</h3><div class="stored-body markdown-content">${n.body_preview?documentPreview(n.body_preview):documentMarkdown(n.body_content||n.content||'본문 없음')}</div>${!curriculum||attachments.length?`<h3>첨부파일 ${attachments.length?attachments.length+'개':''}</h3>${attachments.length?attachments.map(attachmentMarkup).join(''):'<p class="muted">첨부 없음</p>'}`:''}${documentAnalysisMarkup(internal)}`;const actions=dialog.querySelector<HTMLElement>('#notice-dialog-actions')!;actions.innerHTML=`<button type="button" id="edit-document" class="ghost" aria-label="문서·표·메타데이터 수정" title="문서·표·메타데이터 수정"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m16 3 5 5-12 12-6 1 1-6L16 3ZM13 6l5 5"/></svg></button>${noticeDeleteButton(id,n.title,true)}`;actions.querySelector<HTMLButtonElement>("#edit-document")!.onclick=()=>void import("./document-editor").then(({openDocumentEditor})=>openDocumentEditor(id,api,()=>void showNotice(id,curriculum,onChange))).catch(error=>toast(String(error),true));bindNoticeDeletes(actions,{confirm:confirmNoticeDeletion,remove:id=>api(`/notices/${id}`,{method:'DELETE'}),changed:async()=>{noticeDetailRequest++;dialog.close();toast('저장 데이터를 삭제했습니다.');if(onChange)await onChange();else await collection(activeCollectionSection);if(curriculum&&curriculum.documents.length>1)await showCurriculum(curriculum.sourceCode,curriculum.title,onChange)},error:error=>toast(String(error),true)});if(curriculum)bindCurriculumYear(el,selected=>void showNotice(selected,curriculum,onChange));
  const sourceCode=curriculum?.sourceCode||guideSource;
  const collectButton=el.querySelector<HTMLButtonElement>('#refresh-curriculum, #collect-academic-source');
  if(collectButton&&sourceCode&&onChange)bindAcademicSourceCollection(collectButton,sourceCode,onChange);
  el.querySelector<HTMLButtonElement>("#open-original")!.onclick=()=>openExternal(n.url);el.querySelectorAll<HTMLButtonElement>("[data-external-url]").forEach(button=>button.onclick=()=>openExternal(button.dataset.externalUrl!));releaseTableFit=fitDocumentTables(el);await loadAssetPreviews();}catch(error){if(request===noticeDetailRequest)el.innerHTML=`<div class="empty error">${h(error)}</div>`;}}
async function openExternal(url:string){try{await invoke("open_external_url",{url});}catch(error){toast(String(error),true)}}
async function accounts(){
  const d=await api("/accounts");
  document.querySelector("#view")!.innerHTML=`<article class="panel"><div class="list-head"><div><h3>학생 계정 ${d.items.length}개</h3><p class="muted">학생별로 서버에 저장된 포털·LMS 데이터와 대화 모델 연결을 확인합니다. 인증 정보는 표시하지 않습니다.</p></div></div><div class="account-grid">${d.items.length?d.items.map((a:Account)=>`<div class="account student-account"><div><strong>${h(a.name||'이름 확인 중')}</strong><span>${h(a.student_id)} · ${h(a.major||'학과 없음')} · ${a.year?`${a.year}학년`:'학년 정보 없음'}</span></div><div class="account-data-summary"><span>시간표 ${a.has_timetable?'있음':'없음'} · 성적 ${a.has_grade_distribution||a.has_cumulative_grades?'있음':'없음'} · 졸업학점 ${a.has_graduation_credits?'있음':'없음'}</span><span>LMS 과목 ${h(a.lms_course_count)}개 · 항목 ${h(a.lms_task_count)}개 · 개인 모델 ${h(a.llm_accounts?.length||0)}개</span></div><button data-portal-detail="${h(a.student_id)}" class="ghost">포털 정보</button><button data-edit="${h(a.student_id)}" class="ghost">수정</button><button data-delete="${h(a.student_id)}" class="danger">삭제</button></div>`).join(''):'<div class="empty compact">저장된 학생 계정이 없습니다.</div>'}</div></article>`;
  const map=new Map<string,Account>(d.items.map((a:Account)=>[a.student_id,a]));
  document.querySelectorAll<HTMLButtonElement>("[data-portal-detail]").forEach(b=>b.onclick=()=>void showAccountDetail(map.get(b.dataset.portalDetail!)!));
  document.querySelectorAll<HTMLButtonElement>("[data-edit]").forEach(b=>b.onclick=()=>editAccount(map.get(b.dataset.edit!)!));
  document.querySelectorAll<HTMLButtonElement>("[data-delete]").forEach(b=>b.onclick=()=>{
    const studentId=b.dataset.delete!,account=map.get(studentId);
    return confirmAccountChange(b,{
      title:'학생 계정 삭제',
      message:`${account?.name||'학생'} (${studentId})의 KNU 계정과 서버에 저장된 학적·시간표·성적·LMS·대화 기록·개인 LLM 연결을 삭제합니다.\n공주대학교 공식 포털 계정은 삭제되지 않습니다.`,
      label:'삭제',pending:'삭제 중…',success:'학생 계정을 삭제했습니다.',
      run:()=>api(`/accounts/${encodeURIComponent(studentId)}`,{method:'DELETE'}),
      refresh:()=>collection('accounts'),
    });
  });
}
function portalField(label:string,value:unknown){return `<details class="portal-field"><summary>${h(label)} <span>${value==null?'저장된 데이터 없음':'저장됨'}</span></summary>${value==null?'<p class="muted">저장된 데이터가 없습니다.</p>':`<pre>${h(JSON.stringify(value,null,2))}</pre>`}</details>`;}
async function showAccountDetail(a:Account){
  const dialog=document.createElement("dialog");dialog.className="account-dialog";dialog.innerHTML=`<div class="account-dialog-head"><div><h3>${h(a.name||a.student_id)} · 포털 정보</h3><p class="muted">${h(a.student_id)} · 저장된 자료만 표시합니다. 포털 인증 정보는 포함되지 않습니다.</p></div><button type="button" class="ghost" data-close>닫기</button></div><div class="loading">불러오는 중…</div>`;document.body.append(dialog);dialog.querySelector<HTMLButtonElement>("[data-close]")!.onclick=()=>dialog.close();dialog.onclose=()=>dialog.remove();dialog.showModal();
  try{const data=await api(`/accounts/${encodeURIComponent(a.student_id)}/portal-data`);if(!dialog.open)return;const content=`<div class="account-detail"><div class="account-profile"><span>학과 ${h(data.major||'없음')}</span><span>학년 ${data.year?h(data.year)+'학년':'없음'}</span><span>즐겨찾는 과목 ${h((data.favorite_courses||[]).join(', ')||'없음')}</span></div>${portalField('시간표',data.timetable)}${portalField('성적 분포',data.grade_distribution)}${portalField('누적 성적',data.cumulative_grades)}${portalField('졸업 학점',data.graduation_credits)}<section><h4>LMS 과목 ${data.lms_courses.length}개</h4>${data.lms_courses.length?`<div class="account-items">${data.lms_courses.map((c:any)=>`<div><strong>${h(c.course_name)}</strong><span>ID ${h(c.course_id)} · 동기화 ${h(c.synced_at||'기록 없음')}</span></div>`).join('')}</div>`:'<p class="muted">저장된 과목이 없습니다.</p>'}</section><section><h4>LMS 항목 ${data.lms_tasks.length}개</h4>${data.lms_tasks.length?`<div class="account-items">${data.lms_tasks.map((task:any)=>`<div><strong>${h(task.title)}</strong><span>${h(task.course_name||'과목 없음')} · ${h(task.task_type)} · 마감 ${h(task.due_date||'없음')} · ${task.is_done?'완료':'미완료'}</span></div>`).join('')}</div>`:'<p class="muted">저장된 항목이 없습니다.</p>'}</section><section><h4>개인 대화 모델 ${a.llm_accounts?.length||0}개</h4>${a.llm_accounts?.length?`<div class="account-items">${a.llm_accounts.map(llm=>`<div><strong>${llm.active?'● ':''}${h(llm.label)} · ${h(llm.model||'모델 미선택')}</strong><button class="ghost" data-llm-remove="${h(llm.id)}">연결 해제</button></div>`).join('')}</div>`:'<p class="muted">연결된 개인 모델이 없습니다.</p>'}</section></div>`;dialog.querySelector<HTMLElement>(".loading")!.outerHTML=content;dialog.querySelectorAll<HTMLButtonElement>("[data-llm-remove]").forEach(b=>b.onclick=()=>confirmAccountChange(b,{title:"개인 LLM 연결 해제",message:"이 학생의 개인 LLM 연결을 해제할까요?",label:"연결 해제",pending:"해제 중…",success:"개인 LLM 연결을 해제했습니다.",run:()=>api(`/accounts/${encodeURIComponent(a.student_id)}/llm/${encodeURIComponent(b.dataset.llmRemove!)}`,{method:"DELETE"}),refresh:async()=>{dialog.close();await collection('accounts')}}))}catch(error){if(dialog.open)dialog.querySelector<HTMLElement>(".loading")!.outerHTML=`<div class="empty error">${h(error)}</div>`;}
}
function editAccount(a:Account){ const dialog=document.createElement("dialog"); dialog.innerHTML=`<form method="dialog" class="form"><h3>사용자 계정 수정</h3><label>학번<input value="${h(a.student_id)}" disabled/></label>${[["name","이름",a.name],["major","학과",a.major],["year","학년",a.year]].map(([id,l,v])=>`<label>${l}<input id="e-${id}" value="${h(v)}"/></label>`).join('')}<div class="actions"><button value="cancel" class="ghost">취소</button><button id="edit-save" value="default">저장</button></div></form>`;document.body.append(dialog);dialog.showModal();dialog.querySelector<HTMLButtonElement>("#edit-save")!.onclick=async e=>{e.preventDefault();const val=(id:string)=>(dialog.querySelector(`#e-${id}`) as HTMLInputElement).value||null;await api(`/accounts/${encodeURIComponent(a.student_id)}`,{method:"PUT",body:JSON.stringify({name:val("name"),major:val("major"),year:val("year")?Number(val("year")):null})});dialog.close();dialog.remove();toast("사용자 계정을 수정했습니다.");collection('accounts');};dialog.onclose=()=>dialog.remove(); }
async function logs(){ await refreshRuntime(); document.querySelector("#view")!.innerHTML=`<article class="panel"><div class="list-head"><h3>최근 로그</h3><button id="clear-logs" class="ghost">비우기</button></div><pre class="logs">${h(runtime.logs.join('\n')||'아직 로그가 없습니다.')}</pre></article>`; document.querySelector<HTMLButtonElement>("#clear-logs")!.onclick=async()=>{await invoke("clear_logs");logs();}; }

async function crawl(){
  const [s,state,jobs]=await Promise.all([api("/settings"),api("/crawl/status"),api("/document-jobs")]);
  latestCrawlState=state;
  const sources=s.capabilities?.crawl_sources||[]; const saved=s.crawl_request||{};
  const selectedSources=new Set<string>(saved.source_codes?.length?saved.source_codes:sources.map((source:any)=>source.code));
  const locked=Boolean(s.crawl_enabled||state.active||state.pending);
  document.querySelector("#view")!.innerHTML=`<div class="crawl-settings-stack">
    <article class="panel form crawl-settings new-crawl-panel">
      <div class="crawl-heading"><div><span class="eyebrow">NEW COLLECTION</span><h3>새 수집 설정</h3><p class="muted">수집할 소스와 자동 수집 주기를 설정합니다.</p></div><label class="toggle compact"><em>자동 수집</em><input id="crawl-enabled" type="checkbox" ${s.crawl_enabled?'checked':''}/><span></span><strong>${s.crawl_enabled?'ON':'OFF'}</strong></label></div>
      ${locked?`<div class="crawl-lock">${s.crawl_enabled?'자동 수집이 켜져 있어 설정이 잠겼습니다. 수집 설정을 바꾸려면 자동 수집을 끄세요.':'현재 수집이 끝날 때까지 새 수집 설정을 바꿀 수 없습니다.'}</div>`:''}
      <fieldset ${locked?'disabled':''}><div><strong class="field-title">자동 수집 주기</strong><div class="segments">${[1,6,12,24].map(x=>`<button type="button" data-hours="${x}" class="${s.crawl_interval_hours===x?'selected':''}">${x===24?'1일':x+'시간'}</button>`).join('')}</div></div>${settingsPopup('collection-sources','수집 소스',crawlSourceTree(sources,selectedSources),'선택은 새 수집 시작 또는 자동 수집을 켤 때 적용됩니다.')}<p class="muted">본문·첨부 수집이 끝난 공지는 즉시 체크포인트로 보존하고, LLM 정제 후 최종 데이터로 저장합니다. 중단되면 보존된 다음 단계부터 이어집니다.</p><div class="actions"><button id="run-now">새 수집 시작</button></div></fieldset>
    </article>
    <article class="panel" id="document-jobs-panel"></article>
  </div>`;
  const renderDocumentJobs=(items:any[])=>{const panel=document.querySelector<HTMLElement>("#document-jobs-panel");if(!panel)return;panel.innerHTML=`<h3>첨부파일 화면 분석</h3><p class="muted">페이지별 결과를 DB에 보관합니다. 일시정지는 현재 페이지를 저장한 뒤 적용됩니다.</p>${items.length?items.map(job=>`<div class="attachment-item"><strong>${h(job.filename)}</strong><small>${h(({queued:'대기',processing:'처리 중',paused:'일시정지',failed:'실패',complete:'완료'} as Record<string,string>)[job.state]||job.state)} · ${h(job.phase==='render'?'Office 화면 변환':`${job.completed_units} / ${job.unit_count??'?'} 화면`)}</small>${job.last_error?`<p class="muted">${h(job.last_error)}</p>`:''}<div class="actions">${['paused','failed'].includes(job.state)?`<button data-document-job="${h(job.job_id)}" data-action="resume">이어서 처리</button>`:['queued','processing'].includes(job.state)?`<button class="ghost" data-document-job="${h(job.job_id)}" data-action="pause">일시정지</button>`:''}</div></div>`).join(''):'<p class="muted">대기 중인 첨부 분석이 없습니다.</p>'}`;panel.querySelectorAll<HTMLButtonElement>('[data-document-job]').forEach(button=>button.onclick=async()=>{button.disabled=true;try{await api(`/document-jobs/${button.dataset.documentJob}/control`,{method:'POST',body:JSON.stringify({action:button.dataset.action})});renderDocumentJobs((await api('/document-jobs')).items)}catch(error){toast(String(error),true);button.disabled=false}});};
  renderDocumentJobs(jobs.items);
  bindCrawlSourceTree(document.querySelector<HTMLElement>('.source-tree')!);
  bindSettingsPopups(document.querySelector<HTMLElement>('.new-crawl-panel')!,{
    'collection-sources':()=>{
      const checked=new Set([...document.querySelectorAll<HTMLInputElement>('[data-source]:checked')].map(input=>input.dataset.source));
      const count=(group:string)=>sources.filter((source:any)=>source.group_path[0]===group&&checked.has(source.code)).length;
      return `공지 ${count('notice')}개 · 대학생활 ${count('academic')}개 선택`;
    },
  });
  let interval=s.crawl_interval_hours;
  document.querySelectorAll<HTMLButtonElement>("[data-hours]").forEach(b=>b.onclick=()=>{interval=Number(b.dataset.hours);document.querySelectorAll("[data-hours]").forEach(x=>x.classList.remove("selected"));b.classList.add("selected")});
  const request=()=>({mode:"all",start_page:1,end_page:null,recent_days:7,source_codes:[...document.querySelectorAll<HTMLInputElement>("[data-source]:checked")].map(x=>x.dataset.source!)});
  const save=async(crawl_enabled:boolean)=>api("/settings",{method:"PUT",body:JSON.stringify({crawl_enabled,crawl_interval_hours:interval,crawl_request:request()})});
  const enabled=document.querySelector<HTMLInputElement>("#crawl-enabled")!; const enabledLabel=enabled.parentElement!.querySelector("strong")!; enabled.disabled=(state.active||state.pending)&&!s.crawl_enabled;
  enabled.onchange=async()=>{const next=enabled.checked;enabled.disabled=true;try{if(next&&!request().source_codes.length)throw new Error("수집 소스를 하나 이상 선택하세요.");await save(next);enabledLabel.textContent=next?'ON':'OFF';toast(`자동 수집을 ${next?'켰습니다':'껐습니다'}.`);await collection('crawl');}catch(e){enabled.checked=!next;toast(String(e),true);enabled.disabled=false;}};
  document.querySelector<HTMLButtonElement>("#run-now")!.onclick=async()=>{try{const value=request();if(!value.source_codes.length){toast("수집 소스를 하나 이상 선택하세요.",true);return;}await save(false);await api("/crawl/run",{method:"POST",body:JSON.stringify(value)});toast("공지 수집을 시작했습니다.");await collection('crawl');}catch(e){toast(String(e),true)}};
  let pollState=state;const refreshCrawlState=async()=>{try{const [next,documentJobs]=await Promise.all([api("/crawl/status"),api("/document-jobs")]);if(!document.querySelector(".new-crawl-panel"))return;renderDocumentJobs(documentJobs.items);latestCrawlState=next;const controlsChanged=Boolean(next.active)!==Boolean(pollState.active)||Boolean(next.pending)!==Boolean(pollState.pending)||Boolean(next.paused)!==Boolean(pollState.paused)||Boolean(next.stop_requested)!==Boolean(pollState.stop_requested);pollState=next;if(controlsChanged){await collection('crawl');return}renderManagementSummary(next.run||{},latestNoticeStorage,next);pollView(()=>void refreshCrawlState(),2000)}catch{if(document.querySelector(".new-crawl-panel"))pollView(()=>void refreshCrawlState(),2000)}};pollView(()=>void refreshCrawlState(),2000);
}

window.addEventListener("keydown",event=>{if(event.key!=="Escape")return;const dialog=document.querySelector<HTMLDialogElement>("#notice-dialog");if(dialog?.open){event.preventDefault();dialog.close();}});
shell();
void openTab("dashboard").then(() => {
  if (runtime?.model_setup && shouldShowModelSetup(runtime.data_root, runtime.model_setup === "first_launch")) showModelSetup();
});
setInterval(()=>refreshRuntime().catch(()=>{}),4000);

async function network(){
 await refreshRuntime();
 await mountNetworkSettings(document.querySelector<HTMLElement>('#view')!,{
  load:()=>invoke<NetworkStatus>('get_network_settings'),
  save:(settings:NetworkSettings)=>invoke<NetworkStatus>('save_network_settings',{settings}),
  changed:refreshRuntime,notify:toast,
 });
}
