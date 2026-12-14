import type { ServerSnapshot } from "./server-lifecycle";
import "./model-setup.css";

type FileDownloadStatus = {
  available: boolean;
  state: "idle" | "running" | "failed" | "ready";
  downloaded_bytes: number;
  total_bytes: number;
};

type EmbeddingStatus = FileDownloadStatus & { installed: boolean };

export type DocumentModelStatus = {
  enabled: boolean;
  installed: boolean;
  loaded: boolean;
  supported: boolean;
  error: string | null;
  download?: FileDownloadStatus & { error: string | null };
};

type RerankerStatus = {
  enabled: boolean;
  provider: "local";
  model: string;
  max_length: number;
  installed: boolean;
  bytes: number;
  download: { state: "idle" | "running" | "failed" | "complete" };
};

type ModelStatus = {
  embedding: EmbeddingStatus;
  embeddingSelected: boolean;
  reranker: RerankerStatus;
  ocr: DocumentModelStatus;
};

type ModelServerOptions = {
  readRuntime: () => Promise<ServerSnapshot>;
  startServer: () => Promise<unknown>;
  prepareOffice: () => Promise<unknown>;
};

type SetupOptions = ModelServerOptions & {
  dataRoot: string;
  serverRunning: boolean;
  api: <T>(path: string, init?: RequestInit) => Promise<T>;
  formatBytes: (bytes: number) => string;
};

type RowStatus = {
  phase: "idle" | "running" | "ready" | "failed" | "skipped";
  detail: string;
  progress?: number;
};

const embeddingPath = "/settings/managed-embedding";
const rerankerPath = "/settings/reranker";
export const documentModelPath = "/settings/document-model";
const setupKey = (dataRoot: string) => `knu-model-setup-seen:${dataRoot}`;
const models = [
  { id: "embedding", label: "임베딩", name: "BGE-M3", description: "질문과 의미가 비슷한 문서를 찾아요.", size: "약 1.15 GB" },
  { id: "reranker", label: "리랭커", name: "BGE Reranker v2 M3", description: "질문에 더 잘 맞는 문서를 검색 결과 위로 올려요.", size: "약 2.3 GB" },
  { id: "ocr", label: "Document VLM", name: "MinerU2.5-Pro-2605-1.2B", description: "스캔 PDF와 이미지에서 글자와 표를 읽어요.", size: "약 2.33 GB" },
] as const;

type ModelId = typeof models[number]["id"];
type ModelRows = Record<ModelId, RowStatus>;
const canDownload = (row: RowStatus) => row.phase === "idle" || row.phase === "failed";

export function shouldShowModelSetup(dataRoot: string, firstLaunch: boolean): boolean {
  const preference = localStorage.getItem(setupKey(dataRoot));
  return preference === "later" || (firstLaunch && (preference === null || preference === "1"));
}

export function openModelSetup(options: SetupOptions) {
  if (document.querySelector(".model-setup")) return;
  const dialog = document.createElement("dialog");
  dialog.className = "model-setup";
  dialog.setAttribute("aria-labelledby", "model-setup-title");
  dialog.setAttribute("aria-describedby", "model-setup-intro");
  dialog.innerHTML = `
    <header class="model-setup-heading">
      <span class="model-setup-icon" aria-hidden="true">↓</span>
      <div>
        <h2 id="model-setup-title">AI 모델 준비</h2>
        <p id="model-setup-intro">설치할 모델을 선택하세요.</p>
      </div>
    </header>
    <div class="model-setup-body">
      <div class="model-setup-list">
        ${models.map(({ id, label, name, description }) => `
        <section class="model-setup-row" data-model="${id}" aria-labelledby="model-setup-${id}">
          <input type="checkbox" id="model-setup-select-${id}" aria-labelledby="model-setup-${id}" data-select-model>
          <div class="model-setup-row-content">
            <div class="model-setup-row-head">
              <h3 id="model-setup-${id}"><label for="model-setup-select-${id}">${label} <span>(${name})</span></label></h3>
              <span data-state role="status" hidden></span>
            </div>
            <p>${description}</p>
            <progress aria-label="${label} 다운로드 진행 상태" max="100" hidden></progress>
            <small data-detail></small>
          </div>
        </section>`).join("")}
      </div>
      <p class="model-setup-message" role="status" hidden></p>
      <div class="model-setup-guide">
        <strong>모델 설정</strong>
        <p>왼쪽 메뉴의 모델 설정에서 임베딩, 리랭커, 문서 인식 모델을 각각 다운로드할 수 있어요.</p>
        <p data-background-note hidden>창을 닫아도 서버가 켜져 있는 동안 다운로드가 계속돼요.</p>
      </div>
    </div>
    <footer class="model-setup-actions">
      <button type="button" data-hide>다시 보지 않음</button>
      <button type="button" data-later autofocus>나중에</button>
      <button type="button" data-download disabled>선택 모델 다운로드</button>
    </footer>`;

  const later = dialog.querySelector<HTMLButtonElement>("[data-later]")!;
  const hide = dialog.querySelector<HTMLButtonElement>("[data-hide]")!;
  const download = dialog.querySelector<HTMLButtonElement>("[data-download]")!;
  const backgroundNote = dialog.querySelector<HTMLElement>("[data-background-note]")!;
  const message = dialog.querySelector<HTMLElement>(".model-setup-message")!;
  const rows = models.map(model => {
    const row = dialog.querySelector<HTMLElement>(`[data-model="${model.id}"]`)!;
    return {
      model,
      row,
      checkbox: row.querySelector<HTMLInputElement>("[data-select-model]")!,
      stateLabel: row.querySelector<HTMLElement>("[data-state]")!,
      progress: row.querySelector<HTMLProgressElement>("progress")!,
      detail: row.querySelector<HTMLElement>("[data-detail]")!,
    };
  });
  const controller = new AbortController();
  const { signal } = controller;
  let status: ModelStatus | undefined;
  let checking = options.serverRunning;
  const requesting = new Set<ModelId>();
  let generation = 0;
  let active = false;
  let ready = false;
  let timer: number | undefined;
  const requestErrors = new Map<ModelId, string>();

  function showMessage(value: string, error = false) {
    if (message.textContent !== value) message.textContent = value;
    message.hidden = !value;
    message.classList.toggle("is-error", error);
  }

  function render() {
    const states = status ? modelRows(status, options.formatBytes) : undefined;
    const labels = { idle: "", running: "다운로드 중", ready: "설치 완료", failed: "실패", skipped: "건너뜀" };
    rows.forEach(({ model, row, checkbox, stateLabel, progress, detail }) => {
      let state: RowStatus = states?.[model.id] ?? { phase: "idle", detail: model.size };
      const error = requestErrors.get(model.id);
      if (error && canDownload(state)) state = { phase: "failed", detail: error };
      const label = requesting.has(model.id) ? "준비 중…" : labels[state.phase];
      row.dataset.phase = state.phase;
      if (state.phase === "ready" || state.phase === "skipped") checkbox.checked = false;
      checkbox.disabled = checking || requesting.size > 0 || !canDownload(state);
      row.dataset.selected = String(checkbox.checked);
      if (stateLabel.textContent !== label) stateLabel.textContent = label;
      stateLabel.hidden = !label;
      progress.hidden = state.phase !== "running";
      if (state.progress === undefined) progress.removeAttribute("value");
      else progress.value = state.progress;
      if (detail.textContent !== state.detail) detail.textContent = state.detail;
    });
    const selected = rows.filter(({ checkbox }) => checkbox.checked && !checkbox.disabled);
    active = Boolean(states && Object.values(states).some(row => row.phase === "running"));
    ready = Boolean(states && !requesting.size && !active && !selected.length &&
      !canDownload(states.embedding) && !canDownload(states.reranker));
    if (ready) remember("complete");
    download.disabled = !selected.length;
    download.textContent = requesting.size ? "준비 중…" : "선택 모델 다운로드";
    later.textContent = active ? "백그라운드로" : ready ? "완료" : "나중에";
    hide.hidden = ready;
    backgroundNote.hidden = !active;
  }

  async function loadStatus(): Promise<ModelStatus> {
    const [settings, embedding, reranker, ocr] = await Promise.all([
      options.api<{ embedding: { provider: string } }>("/settings", { signal }),
      options.api<EmbeddingStatus>(embeddingPath, { signal }),
      options.api<RerankerStatus>(rerankerPath, { signal }),
      options.api<DocumentModelStatus>(documentModelPath, { signal }),
    ]);
    return { embedding, embeddingSelected: settings.embedding.provider === "mlx", reranker, ocr };
  }

  function scheduleCheck() {
    if (active && !requesting.size && !signal.aborted) timer = window.setTimeout(check, 1200);
  }

  async function check() {
    const version = generation;
    try {
      const current = await loadStatus();
      if (signal.aborted || version !== generation) return;
      status = current;
      showMessage("");
    } catch {
      const runtime = active && !signal.aborted ? await options.readRuntime().catch(() => null) : null;
      if (signal.aborted || version !== generation) return;
      showMessage("모델 상태를 확인하지 못했어요. KNU 서버가 실행 중인지 확인해 주세요.", true);
      if (runtime && !runtime.running) status = undefined;
    } finally {
      if (!signal.aborted && version === generation) {
        checking = false;
        render();
        scheduleCheck();
      }
    }
  }

  async function start() {
    if (checking || requesting.size) return;
    const selected = rows.filter(({ checkbox }) => checkbox.checked && !checkbox.disabled).map(({ model }) => model.id);
    if (!selected.length) return;
    for (const id of selected) {
      requesting.add(id);
      requestErrors.delete(id);
    }
    generation++;
    window.clearTimeout(timer);
    remember("later");
    showMessage("KNU 서버에 연결하고 있어요.");
    render();
    try {
      await ensureModelServer(options, showMessage, signal);
      if (signal.aborted) return;
      const current = await loadStatus();
      if (signal.aborted) return;
      status = current;
      showMessage("");
      const states = modelRows(current, options.formatBytes);
      await Promise.all(selected.filter(id => canDownload(states[id])).map(async id => {
        try {
          await downloadModel(id, current);
        } catch (error) {
          requestErrors.set(id, error instanceof Error ? error.message : String(error));
        }
      }));
    } catch (error) {
      showMessage(error instanceof Error ? error.message : String(error), true);
    } finally {
      if (!signal.aborted) {
        requesting.clear();
        render();
        scheduleCheck();
      }
    }
  }

  async function downloadModel(id: ModelId, current: ModelStatus) {
    if (id === "embedding") {
      current.embedding = await options.api<EmbeddingStatus>(embeddingPath, { method: "POST", signal });
    } else if (id === "reranker") {
      const { enabled, provider, model, max_length } = current.reranker;
      current.reranker = await options.api<RerankerStatus>(`${rerankerPath}/download`, {
        method: "POST", signal, body: JSON.stringify({ enabled, provider, model, max_length }),
      });
    } else {
      current.ocr = await options.api<DocumentModelStatus>(`${documentModelPath}/download`, { method: "POST", signal });
    }
  }

  function remember(preference: "later" | "hidden" | "complete") {
    if (localStorage.getItem(setupKey(options.dataRoot)) !== "hidden") {
      localStorage.setItem(setupKey(options.dataRoot), preference);
    }
  }

  function dismiss(hideNextTime = false) {
    if (hideNextTime) remember("hidden");
    else if (!ready) remember("later");
    controller.abort();
    window.clearTimeout(timer);
    dialog.close();
    dialog.remove();
  }

  rows.forEach(({ checkbox }) => { checkbox.onchange = render; });
  download.onclick = () => void start();
  later.onclick = () => dismiss();
  hide.onclick = () => dismiss(true);
  dialog.oncancel = event => {
    event.preventDefault();
    dismiss();
  };
  render();
  document.body.append(dialog);
  dialog.showModal();
  if (options.serverRunning) void check();
}

export async function ensureModelServer(
  options: ModelServerOptions, showMessage: (value: string) => void, signal?: AbortSignal,
) {
  let runtime = await options.readRuntime();
  let retriedOffice = false;
  while (!signal?.aborted && !runtime.running) {
    const office = runtime.office_setup;
    if (office && office.phase !== "ready") {
      if (office.phase === "failed" && retriedOffice) throw new Error(office.message);
      if (office.phase === "failed" || office.phase === "pending") {
        retriedOffice = true;
        await options.prepareOffice();
      }
      showMessage("서버를 시작하기 전에 Office 문서 처리 환경을 준비하고 있어요.");
    } else if (!runtime.operation || runtime.operation === "idle") {
      showMessage("모델을 내려받을 KNU 서버를 시작하고 있어요.");
      try {
        await options.startServer();
      } finally {
        runtime = await options.readRuntime();
      }
      if (!runtime.running) throw new Error("KNU 서버를 시작하지 못했어요. 다시 시도해 주세요.");
      return;
    } else {
      showMessage(runtime.operation_message || "KNU 서버가 준비되기를 기다리고 있어요.");
    }
    await new Promise(resolve => window.setTimeout(resolve, 600));
    if (!signal?.aborted) runtime = await options.readRuntime();
  }
}

function modelRows({ embedding, embeddingSelected, reranker, ocr }: ModelStatus, formatBytes: SetupOptions["formatBytes"]): ModelRows {
  let embeddingRow: RowStatus = { phase: "idle", detail: formatBytes(embedding.total_bytes) };
  if (!embeddingSelected) embeddingRow = { phase: "skipped", detail: "다른 임베딩 모델을 사용 중이에요." };
  else if (!embedding.available) embeddingRow = { phase: "skipped", detail: "현재 환경에서 이 모델을 사용할 수 없어요." };
  else if (embedding.installed) embeddingRow = { phase: "ready", detail: formatBytes(embedding.total_bytes) };
  else if (embedding.state === "failed") embeddingRow = { phase: "failed", detail: "다운로드 또는 파일 확인에 실패했어요." };
  else if (embedding.state === "running") embeddingRow = downloadingRow(embedding, formatBytes);

  let rerankerRow: RowStatus = { phase: "idle", detail: "약 2.3 GB" };
  if (!reranker.enabled) rerankerRow = { phase: "skipped", detail: "리랭커가 꺼져 있어요." };
  else if (reranker.download.state === "running") rerankerRow = { phase: "running", detail: "약 2.3 GB" };
  else if (reranker.installed) rerankerRow = { phase: "ready", detail: formatBytes(reranker.bytes) };
  else if (["failed", "complete"].includes(reranker.download.state)) {
    rerankerRow = { phase: "failed", detail: "모델 파일을 준비하지 못했어요." };
  }
  return { embedding: embeddingRow, reranker: rerankerRow, ocr: ocrRow(ocr, formatBytes) };
}

function ocrRow(ocr: DocumentModelStatus, formatBytes: SetupOptions["formatBytes"]): RowStatus {
  const download = ocr.download;
  const size = download ? formatBytes(download.total_bytes) : "약 2.33 GB";
  if (download?.state === "running") return downloadingRow(download, formatBytes);
  if (!ocr.enabled) return { phase: "skipped", detail: "OCR이 꺼져 있어요." };
  if (ocr.installed) return { phase: "ready", detail: download ? size : "모델 설치됨" };
  if (!download?.available) return { phase: "skipped", detail: "현재 환경에서는 직접 다운로드할 수 없어요." };
  if (download.state === "failed") return { phase: "failed", detail: "다운로드 또는 파일 확인에 실패했어요." };
  return { phase: "idle", detail: size };
}

function downloadingRow(download: FileDownloadStatus, formatBytes: SetupOptions["formatBytes"]): RowStatus {
  return {
    phase: "running",
    detail: `${formatBytes(download.downloaded_bytes)} / ${formatBytes(download.total_bytes)}`,
    progress: download.total_bytes > 0 ? Math.min(100, 100 * download.downloaded_bytes / download.total_bytes) : undefined,
  };
}
