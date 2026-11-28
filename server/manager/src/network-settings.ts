import './network-settings.css';
import { refreshIcon } from './console-ui';

export type NetworkSettings = { port: number };
export type NetworkStatus = {
 settings: NetworkSettings; localUrl: string; clientUrls: string[]; mcpUrls: string[];
 apiRunning: boolean; gatewayRunning: boolean; certificatePath: string | null;
};
type Options = {
 load: () => Promise<NetworkStatus>; save: (settings: NetworkSettings) => Promise<NetworkStatus>;
 changed: () => Promise<void>; notify: (message: string, error?: boolean) => void;
};
const h = (value: unknown) => String(value ?? '').replace(/[&<>"']/g, c => ({ '&':'&amp;', '<':'&lt;', '>':'&gt;', '"':'&quot;', "'":'&#39;' }[c]!));
const icon = (name: 'server'|'link'|'lock'|'copy'|'refresh') => {
 const paths = {
  server:'<rect x="3" y="3" width="18" height="7" rx="2"/><rect x="3" y="14" width="18" height="7" rx="2"/><path d="M7 6.5h.01M7 17.5h.01M11 6.5h6M11 17.5h6"/>',
  link:'<path d="m10 13 4-4M8 16l-1 1a4 4 0 0 1-6-6l4-4a4 4 0 0 1 6 0m2 1 1-1a4 4 0 0 1 6 6l-4 4a4 4 0 0 1-6 0" transform="translate(1 0)"/>',
  lock:'<rect x="5" y="10" width="14" height="11" rx="2"/><path d="M8 10V7a4 4 0 0 1 8 0v3m-4 5v2"/>',
  copy:'<rect x="8" y="8" width="12" height="13" rx="2"/><path d="M16 8V5a2 2 0 0 0-2-2H5a2 2 0 0 0-2 2v9a2 2 0 0 0 2 2h3"/>',
  refresh:'<path d="M20 7v5h-5M4 17v-5h5M6.1 6.1a8 8 0 0 1 13.5 4M4.4 13.9a8 8 0 0 0 13.5 4"/>',
 };
 return `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${paths[name]}</svg>`;
};
const copy = (label: string, value: string) => `<button type="button" class="net-copy" aria-label="${h(label)} 복사" data-copy-address="${h(value)}">${icon('copy')}<span>복사</span></button>`;
function overview(status: NetworkStatus) {
 const healthy = status.apiRunning && status.gatewayRunning;
 const label = healthy ? '연결 서비스 실행 중' : status.apiRunning || status.gatewayRunning ? '일부 서비스 중지' : '연결 서비스 중지';
 const state = (running: boolean) => `<span class="net-state ${running ? 'is-running' : ''}"><i></i>${running ? '실행 중' : '중지됨'}</span>`;
 let port = '미설정';
 try { const url = new URL(status.clientUrls[0]); port = url.port || (url.protocol === 'https:' ? '443' : '80'); } catch { /* no configured endpoint */ }
 return `<div class="net-overview"><div class="net-service-heading"><div class="net-service-title">${icon('server')}<div><span class="net-kicker">NETWORK SERVICES</span><h2>네트워크 서비스</h2></div></div><span class="net-service-state ${healthy ? 'is-healthy' : ''}"><i></i>${label}</span></div></div><div class="net-service-grid"><div><span class="net-service-label">HTTPS 게이트웨이</span>${state(status.gatewayRunning)}</div><div><span class="net-service-label">KNU API</span>${state(status.apiRunning)}</div><div><span class="net-service-label">외부 HTTPS 포트</span><strong class="net-service-port">${h(port)}</strong></div></div>`;
}
function endpoints(status: NetworkStatus) {
 const row = (label: string, caption: string, url: string) => `<div class="net-endpoint"><div class="net-endpoint-label"><strong>${label}</strong><span>${caption}</span></div><code>${h(url)}</code>${copy(label+' 주소', url)}</div>`;
 return `<div class="net-section-heading"><div><h3>클라이언트 접속 주소</h3><p>앱과 외부 프로그램이 서버에 연결할 때 사용하는 주소입니다.</p></div><span class="net-tag">HTTPS</span></div>${status.clientUrls.map(url => row('앱 서버', 'KNU 앱 연결', url)).join('')}${status.mcpUrls.map(url => row('MCP 서버', '외부 AI 도구 연결', url)).join('')}${status.clientUrls.length ? '' : '<div class="net-empty">등록된 접속 주소가 없습니다. 서버 로그에서 HTTPS 구성을 확인하세요.</div>'}`;
}
function security(status: NetworkStatus) {
 const internal = Boolean(status.certificatePath);
 return `<div class="net-section-heading"><div class="net-heading-with-icon">${icon('lock')}<h3>HTTPS 인증서</h3></div><span class="net-tag ${internal ? 'is-local' : ''}">${internal ? '자체 발급' : status.clientUrls.length ? '공개 인증서 모드' : '미설정'}</span></div>${internal ? `<p class="net-security-description">연결 기기에서 루트 인증서를 신뢰하도록 등록해야 합니다.</p><details class="net-detail"><summary>루트 인증서 위치</summary><div class="net-certificate-file"><code>${h(status.certificatePath)}</code>${copy('인증서 경로',status.certificatePath!)}</div><p>기기에 전달할 파일은 <code>root.crt</code>입니다. 개인 키는 서버에 보관하세요.</p></details>` : `<p class="net-security-description">${status.clientUrls.length ? '인증서 발급과 갱신은 HTTPS 게이트웨이에서 처리합니다.' : '게이트웨이가 구성되면 인증서 정보를 표시합니다.'}</p>`}`;
}
export async function mountNetworkSettings(root: HTMLElement, options: Options) {
 let status = await options.load();
 root.innerHTML = `<div class="net-console"><section class="net-overview-group"><div id="network-overview">${overview(status)}</div><button type="button" class="net-refresh" id="network-refresh" aria-label="상태 새로고침" title="새로고침">${refreshIcon}</button></section><section class="net-card net-endpoints" id="network-addresses">${endpoints(status)}</section><div class="net-settings-grid"><section class="net-card net-configuration"><div class="net-section-heading"><div><h3>내부 API 설정</h3><p>HTTPS 게이트웨이가 요청을 전달할 서버입니다.</p></div></div><form id="network-form"><div class="net-port-row"><label for="network-port">API 포트<input id="network-port" name="port" type="number" min="1024" max="65535" required value="${status.settings.port}"></label><button type="submit" class="net-apply">변경 사항 적용</button></div><p class="net-form-help">실행 중인 API와 게이트웨이에 적용됩니다.</p><p id="network-error" role="alert"></p></form><details class="net-detail net-internal"><summary>내부 관리 주소</summary><div class="net-internal-url"><code id="network-local-url">${h(status.localUrl)}</code><span id="network-local-copy">${copy('내부 API 주소',status.localUrl)}</span></div><p>서버 컴퓨터 전용입니다. 클라이언트에는 위 HTTPS 주소를 사용하세요.</p></details></section><section class="net-card net-security" id="network-security">${security(status)}</section></div></div>`;
 const form = root.querySelector<HTMLFormElement>('#network-form')!;
 const port = form.elements.namedItem('port') as HTMLInputElement;
 const submit = form.querySelector<HTMLButtonElement>('[type=submit]')!;
 const refresh = root.querySelector<HTMLButtonElement>('#network-refresh')!;
 const bindCopies = () => root.querySelectorAll<HTMLButtonElement>('[data-copy-address]').forEach(button => button.onclick = async () => {
  try { await navigator.clipboard.writeText(button.dataset.copyAddress!); options.notify('주소를 복사했습니다.'); }
  catch { options.notify('복사할 수 없습니다. 주소를 직접 선택해 복사하세요.',true); }
 });
 const update = (next: NetworkStatus) => {
  status = next;
  root.querySelector('#network-overview')!.innerHTML = overview(next);
  root.querySelector('#network-addresses')!.innerHTML = endpoints(next);
  const detailsOpen = root.querySelector<HTMLDetailsElement>('#network-security details')?.open;
  root.querySelector('#network-security')!.innerHTML = security(next);
  const details = root.querySelector<HTMLDetailsElement>('#network-security details');
  if(details && detailsOpen) details.open = true;
  root.querySelector('#network-local-url')!.textContent = next.localUrl;
  root.querySelector('#network-local-copy')!.innerHTML = copy('내부 API 주소',next.localUrl);
  bindCopies();
 };
 bindCopies();
 refresh.onclick = async () => {
  refresh.disabled = true;
  try { const dirty = Number(port.value) !== status.settings.port; const next = await options.load(); update(next); if(!dirty) port.value = String(next.settings.port); }
  catch(error) { options.notify(String(error),true); }
  finally { refresh.disabled = false; }
 };
 form.onsubmit = async event => {
  event.preventDefault(); submit.disabled = true; refresh.disabled = true; submit.textContent = '적용 중…';
  const error = root.querySelector<HTMLElement>('#network-error')!; error.textContent = '';
  try { const next = await options.save({port:Number(port.value)}); update(next); port.value = String(next.settings.port); await options.changed(); options.notify('네트워크 설정을 적용했습니다.'); }
  catch(e) { error.textContent = String(e); options.notify(String(e),true); }
  finally { submit.disabled = false; refresh.disabled = false; submit.textContent = '변경 사항 적용'; }
 };
}
