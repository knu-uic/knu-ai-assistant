/** Manager notification visibility only; never alter crawl/checkpoint data. */
type Notice = { url?:string; status?:string };
const completed = (notice:Notice) => ['complete','skipped','excluded'].includes(notice.status||'');
export class CrawlNotifications {
 private run = '';
 private dismissed = new Set<string>();
 private readonly key: string;
 constructor(namespace:string, private readonly storage:Pick<Storage,'getItem'|'setItem'>|undefined = (()=>{try{return globalThis.localStorage;}catch{return undefined;}})()) {
  this.key=`knu-crawl-notifications:${namespace}`;
  try {const data=JSON.parse(this.storage?.getItem(this.key)||'{}');if(typeof data.run==='string'&&Array.isArray(data.dismissed)){this.run=data.run;this.dismissed=new Set(data.dismissed.filter((url:unknown)=>typeof url==='string'));}} catch {/* Still works in memory if local storage is unavailable. */}
 }
 private persist(){try{this.storage?.setItem(this.key,JSON.stringify({run:this.run,dismissed:[...this.dismissed]}));}catch{/* Clearing notifications must not affect the collector. */}}
 private select(run:any){
  const key=String(run.started_at||run.job_id||run.id||'current');
  if(this.run!==key){this.run=key;this.dismissed.clear();this.persist();}
 }
 visible<T extends Notice>(run:any,notices:T[]):T[]{
  this.select(run);
  // A previously completed URL being processed again is a new notification.
  let changed=false;
  for(const notice of notices)if(notice.url&&!completed(notice)&&this.dismissed.delete(notice.url))changed=true;
  if(changed)this.persist();
  return notices.filter(notice=>!completed(notice)||!notice.url||!this.dismissed.has(notice.url));
 }
 clearCompleted(run:any,notices:Notice[]):number{
  this.select(run);let count=0;
  for(const notice of notices)if(notice.url&&completed(notice)&&!this.dismissed.has(notice.url)){this.dismissed.add(notice.url);count++;}
  if(count)this.persist();return count;
 }
}
