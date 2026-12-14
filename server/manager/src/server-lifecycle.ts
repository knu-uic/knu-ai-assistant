export type OfficeSetup = {
 phase: 'pending'|'preparing'|'ready'|'failed';
 message: string;
};
export type ServerSnapshot = {
 office_setup?: OfficeSetup|null;
 running: boolean; operation?: 'idle'|'starting'|'stopping'; operation_message?: string; operation_error?: string|null;
 api_running?: boolean; worker_running?: boolean; database_running?: boolean; redis_running?: boolean;
};
let pending: 'starting'|'stopping'|null = null;
export const serverOperation = (status: ServerSnapshot) => pending || status.operation || 'idle';
const officeSetupPending = (status: ServerSnapshot) => Boolean(status.office_setup && status.office_setup.phase !== 'ready');
export function updatePowerUI(root: HTMLElement, status: ServerSnapshot) {
 const phase = serverOperation(status), busy = phase !== 'idle';
 const label = phase === 'starting' ? '서버 시작 중' : phase === 'stopping' ? '서버 종료 중' : status.running ? '서버 실행 중' : '서버 중지됨';
 const button = root.querySelector<HTMLButtonElement>('#power');
 if(button) {
  button.disabled = busy || (!status.running && officeSetupPending(status)); button.setAttribute('aria-busy',String(busy)); button.classList.toggle('is-busy',busy);
  button.innerHTML = busy ? `<span class="console-spinner" aria-hidden="true"></span>${phase === 'starting' ? '시작 중…' : '종료 중…'}` : status.running ? '서버 종료' : '서버 실행';
  button.classList.toggle('stop',!busy && status.running);
 }
 const refresh = root.querySelector<HTMLButtonElement>('#dashboard-refresh'); if(refresh) refresh.disabled = busy;
 const badge = root.querySelector<HTMLElement>('#server-state');
 if(badge) {badge.textContent=label;badge.classList.toggle('on',!busy && status.running);badge.classList.toggle('is-pending',busy);}
 const region = root.querySelector<HTMLElement>('#server-operation');
 if(region) {
  region.hidden = !busy && !status.operation_error;
  region.classList.toggle('is-error',!busy && Boolean(status.operation_error));
  region.textContent = busy ? status.operation_message || (phase==='starting' ? '실행 환경을 확인하고 있습니다.' : '서버 프로세스를 종료하고 있습니다.') : status.operation_error || '';
 }
 root.querySelectorAll<HTMLElement>('[data-runtime-service]').forEach(item=>{
  if(item.dataset.external==='true')return;
  const running=Boolean(status[item.dataset.runtimeService as keyof ServerSnapshot]);
  item.textContent=running ? (phase==='stopping'?'종료 중…':'실행 중') : phase==='starting'?'준비 중…':'중지됨';
 });
}
export function bindServerPower<T extends ServerSnapshot>(root: HTMLElement, options: {
 current:()=>T; read:()=>Promise<T>; changed:(status:T)=>void; invoke:(command:string)=>Promise<unknown>;
 complete:()=>Promise<void>; error:(message:string)=>void;
}) {
 updatePowerUI(root,options.current());
 const button=root.querySelector<HTMLButtonElement>('#power'); if(!button)return;
 button.onclick=async()=>{
  const status = options.current();
  if(serverOperation(status)!=='idle' || (!status.running && officeSetupPending(status)))return;
  const starting=!status.running;
  pending=starting?'starting':'stopping';
  updatePowerUI(root,{...options.current(),operation_message:'',operation_error:null});
  let finished=false, timer:ReturnType<typeof setTimeout>|undefined;
  const poll=async()=>{
   try {const status=await options.read();if(!finished)options.changed(status);}catch{/* Keep the active operation visible during transient IPC errors. */}
   if(!finished)timer=setTimeout(poll,400);
  };
  timer=setTimeout(poll,100);
  let failure:unknown;
  try {await options.invoke(starting?'start_server':'stop_server');}catch(error){failure=error;}
  finally {finished=true;if(timer)clearTimeout(timer);pending=null;}
  try {await options.complete();}catch(error){options.error(String(error));updatePowerUI(root,options.current());}
  if(failure) options.error(String(failure));
 };
}
