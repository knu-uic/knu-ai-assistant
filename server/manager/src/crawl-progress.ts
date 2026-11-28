/** URL is the sole notice-state key. Page groups contain location references only. */
export function canonicalCrawlRun(input:any):any {
  if(!input?.sources&&!input?.notices)return input||{};
  const run=structuredClone(input), notices=run.notices||(run.notices={});
  const authoritative=new Set(Object.keys(notices));
  for(const [code,source] of Object.entries(run.sources||{}) as [string,any][]){
    for(const page of Object.values(source.pages||{}) as any[]){
      delete page.notice_urls;
      for(const [url,legacy] of Object.entries(page.notices||{}) as [string,any][]){
        const candidate={...legacy,url,source_code:code,source_name:source.name||code};
        const old=notices[url];
        if(!old)notices[url]=candidate;
        else if(!authoritative.has(url)){
          const finished=(n:any)=>['complete','skipped','excluded'].includes(n.status);
          const chosen=finished(old)&&!finished(candidate)?old:candidate;
          notices[url]={...chosen,attachments:{...(old.attachments||{}),...(candidate.attachments||{})}};
        }
      }
      delete page.notices;
    }
  }
  for(const notice of Object.values(notices) as any[])delete notice.page;
  const counts=(items:any[])=>({discovered:items.length,
    processed:items.filter(n=>['complete','skipped','excluded','failed'].includes(n.status)).length,
    saved:items.filter(n=>n.status==='complete').length,
    failed:items.filter(n=>n.status==='failed').length});
  for(const [code,source] of Object.entries(run.sources||{}) as [string,any][]){
    Object.assign(source,counts(Object.values(notices).filter((n:any)=>n.source_code===code)));
  }
  return Object.assign(run,counts(Object.values(notices)));
}
