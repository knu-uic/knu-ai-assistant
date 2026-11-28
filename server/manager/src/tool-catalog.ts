import { consoleIcon, refreshButton } from "./console-ui";
import "./tool-catalog.css";

type CatalogTool = {
  public_name: string;
  description: string;
  group?: string;
  enabled: boolean;
  input_schema: { properties?: Record<string, unknown> };
  annotations?: { readOnlyHint?: boolean; destructiveHint?: boolean };
};

type ToolCatalog = {
  items?: CatalogTool[];
  harness_items?: CatalogTool[];
  group_descriptions?: Record<string, string>;
};

const scopes = { mcp: "KNU MCP", harness: "KNU PICK 하네스 전용" };
type Scope = keyof typeof scopes;
type CatalogEntry = CatalogTool & { scope: Scope };

const searchIcon = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><circle cx="10.5" cy="10.5" r="6.5"/><path d="m16 16 4 4"/></svg>';
const chevron = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><path d="m9 6 6 6-6 6"/></svg>';

function entryId(tool: CatalogEntry) {
  return `${tool.scope}:${tool.public_name}`;
}

export async function mountToolCatalog(
  view: HTMLElement,
  load: () => Promise<ToolCatalog>,
  escape: (value: unknown) => string,
) {
  view.innerHTML = `<section class="catalog" aria-labelledby="catalog-title">
    <header class="catalog-header">
      <div class="catalog-heading">
        <span class="catalog-heading-icon">${consoleIcon("tools")}</span>
        <h1 id="catalog-title">도구 카탈로그</h1>
      </div>
      <div class="catalog-header-actions"><span data-catalog-total></span>${refreshButton("tools-refresh")}</div>
    </header>
    <p class="catalog-error" role="alert" hidden></p>
    <div class="catalog-toolbar">
      <div class="catalog-filters" role="group" aria-label="도구 범위">
        <button type="button" data-catalog-scope="all" aria-pressed="true">전체</button>
        <button type="button" data-catalog-scope="mcp" aria-pressed="false">KNU MCP</button>
        <button type="button" data-catalog-scope="harness" aria-pressed="false">KNU PICK</button>
      </div>
      <label class="catalog-search">${searchIcon}<input type="search" aria-label="도구 검색" placeholder="이름 또는 설명으로 검색"></label>
    </div>
    <div class="catalog-workspace" aria-busy="true">
      <div class="catalog-list"><p class="catalog-empty" role="status">도구를 불러오는 중…</p></div>
      <div class="catalog-detail" role="region" aria-label="도구 상세" hidden></div>
    </div>
  </section>`;

  const root = view.querySelector<HTMLElement>(".catalog")!;
  const list = root.querySelector<HTMLElement>(".catalog-list")!;
  const detail = root.querySelector<HTMLElement>(".catalog-detail")!;
  const total = root.querySelector<HTMLElement>("[data-catalog-total]")!;
  const errorBox = root.querySelector<HTMLElement>(".catalog-error")!;
  const workspace = root.querySelector<HTMLElement>(".catalog-workspace")!;
  const search = root.querySelector<HTMLInputElement>("input")!;
  const refresh = root.querySelector<HTMLButtonElement>("#tools-refresh")!;
  const filters = root.querySelectorAll<HTMLButtonElement>("[data-catalog-scope]");
  let entries: CatalogEntry[] = [];
  let groupDescriptions: ToolCatalog["group_descriptions"];
  let scope: Scope | "all" = "all";
  let selected = "";
  let loaded = false;

  function showDetail(tool?: CatalogEntry) {
    detail.hidden = !tool;
    workspace.classList.toggle("has-detail", Boolean(tool));
    if (!tool) {
      detail.replaceChildren();
      return;
    }
    const readOnly = tool.annotations?.readOnlyHint;
    const permission = readOnly === true ? "읽기 전용" : readOnly === false ? "쓰기 가능" : "";
    const groupDescription = tool.group && groupDescriptions?.[tool.group];
    detail.innerHTML = `<div class="catalog-detail-head">
      <div class="catalog-detail-path" data-scope="${tool.scope}">
        <span>${scopes[tool.scope]}</span>${tool.group && tool.scope === "mcp" ? `${chevron}<code title="${escape(groupDescription)}">${escape(tool.group)}</code>` : ""}
      </div>
      <h2><code>${escape(tool.public_name)}</code></h2>
      <div class="catalog-tags">${permission ? `<span>${permission}</span>` : ""}
        ${!tool.enabled ? "<span>비활성</span>" : ""}${tool.annotations?.destructiveHint === true ? '<span class="catalog-warning">데이터 변경 주의</span>' : ""}</div>
    </div>
    <div class="catalog-detail-body">
      <section class="catalog-prompt">
        <h3>도구 설명</h3>
        <p>${escape(tool.description) || "등록된 설명이 없습니다."}</p>
      </section>
      <details class="catalog-schema">
        <summary><span>입력 스키마</span><span class="catalog-count">인자 ${Object.keys(tool.input_schema.properties ?? {}).length}개</span>${chevron}</summary>
        <pre tabindex="0" aria-label="입력 스키마 JSON"><code>${escape(JSON.stringify(tool.input_schema, null, 2))}</code></pre>
      </details>
    </div>`;
  }

  function renderResults() {
    if (!loaded) return;
    const query = search.value.trim().toLowerCase();
    const matches = entries.filter(tool => (scope === "all" || tool.scope === scope) &&
      [tool.public_name, tool.description, tool.group, scopes[tool.scope]].some(value => value?.toLowerCase().includes(query)));
    const activeTool = matches.find(tool => entryId(tool) === selected) ?? matches[0];
    if (activeTool) selected = entryId(activeTool);

    list.innerHTML = (Object.keys(scopes) as Scope[]).map(key => {
      const tools = matches.filter(tool => tool.scope === key);
      if (!tools.length) return "";
      return `<section class="catalog-group" data-scope="${key}" aria-labelledby="catalog-group-${key}">
        <div class="catalog-group-head">
          <h2 id="catalog-group-${key}">${scopes[key]}</h2><span class="catalog-count">${tools.length}개</span>
        </div>
        <ul>${tools.map(tool => `<li>
          <button type="button" class="catalog-tool" data-tool-id="${escape(entryId(tool))}" aria-pressed="${entryId(tool) === selected}">
            <code>${escape(tool.public_name)}</code>${chevron}
          </button>
        </li>`).join("")}</ul>
      </section>`;
    }).join("") || `<p class="catalog-empty" role="status">${query ? "검색 결과가 없습니다." : "표시할 도구가 없습니다."}</p>`;
    showDetail(activeTool);
  }

  list.addEventListener("click", event => {
    const button = (event.target as Element).closest<HTMLButtonElement>("[data-tool-id]");
    if (!button || button.dataset.toolId === selected) return;
    const tool = entries.find(entry => entryId(entry) === button.dataset.toolId);
    if (!tool) return;
    list.querySelector('[aria-pressed="true"]')?.setAttribute("aria-pressed", "false");
    button.setAttribute("aria-pressed", "true");
    selected = entryId(tool);
    showDetail(tool);
  });
  search.addEventListener("input", renderResults);
  filters.forEach(button => button.addEventListener("click", () => {
    scope = button.dataset.catalogScope as typeof scope;
    filters.forEach(filter => filter.setAttribute("aria-pressed", String(filter === button)));
    renderResults();
  }));

  async function reload() {
    refresh.disabled = true;
    errorBox.hidden = true;
    workspace.setAttribute("aria-busy", "true");
    try {
      const catalog = await load();
      if (!root.isConnected) return;
      entries = [
        ...(catalog.items ?? []).map(tool => ({ ...tool, scope: "mcp" as const })),
        ...(catalog.harness_items ?? []).map(tool => ({ ...tool, scope: "harness" as const })),
      ];
      groupDescriptions = catalog.group_descriptions;
      total.textContent = `전체 ${entries.length}개`;
      loaded = true;
      renderResults();
    } catch (error) {
      if (!root.isConnected) return;
      if (!loaded) list.replaceChildren();
      errorBox.hidden = false;
      errorBox.textContent = error instanceof Error ? error.message : "도구 목록을 불러오지 못했습니다.";
    } finally {
      refresh.disabled = false;
      workspace.setAttribute("aria-busy", "false");
    }
  }

  refresh.onclick = () => void reload();
  await reload();
}
