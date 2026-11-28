"""Scope-specific list collection; persist each page before reporting progress."""
from __future__ import annotations
import ssl
import time
import urllib.request
from concurrent.futures import ThreadPoolExecutor, as_completed
from typing import Any
from crawlers.methods.board_notice import BoardNoticeCrawler
from crawlers.registry import CRAWLERS
from db.documents import register_crawl_records, upsert_source


def select_sources(source_kind='notice', source_codes=None):
    if source_kind not in {'notice','academic'}: raise ValueError('공지 또는 대학생활을 선택하세요.')
    eligible=[c for c in CRAWLERS if c.KIND==source_kind]
    codes=list(dict.fromkeys(source_codes or []))
    if set(codes)-{c.SOURCE_CODE for c in eligible}:
        raise ValueError('현재 화면에서 목록 동기화를 지원하지 않는 소스입니다.')
    selected=[c for c in eligible if not codes or c.SOURCE_CODE in codes]
    if not selected: raise ValueError('동기화할 소스가 없습니다.')
    return selected


def _single_document_record(crawler: Any) -> dict:
    config=crawler.config;url=config.page_url
    context=ssl.create_default_context() if getattr(config,'verify_ssl',True) else ssl._create_unverified_context()
    context.set_ciphers('DEFAULT@SECLEVEL=1')
    request=urllib.request.Request(url,headers={'User-Agent':'Mozilla/5.0'})
    with urllib.request.urlopen(request,context=context,timeout=30) as response:
        status=int(getattr(response,'status',200))
        if status>=400:raise RuntimeError(f'HTTP {status}')
    return {'url':url,'title':crawler.SOURCE_NAME,'posted_at':None,'is_pinned':False}


def _sync_source(crawler, progress=None, force_full=False):
    started=time.perf_counter();seen=set();completed=0;registered=0;new=0;pages=None;skipped=0;mode='full'
    def report(status, **fields):
        if progress:progress({'code':crawler.SOURCE_CODE,'name':crawler.SOURCE_NAME,'status':status,
            'pages_total':pages,'pages_completed':completed,'pages_skipped':skipped,'mode':mode,'notices':registered,'new':new,**fields})
    report('detecting')
    sid=upsert_source(crawler.SOURCE_CODE,crawler.SOURCE_NAME,crawler.KIND,crawler.DEPARTMENT,crawler.BASE_URL)
    from db import list_sync_checkpoint as history
    source_signature=history.signature(crawler)
    previous=history.checkpoint(sid,source_signature) if not force_full and isinstance(crawler,BoardNoticeCrawler) else None
    if previous:mode='incremental'
    try:
        pages,head=crawler.collect_list_head() if isinstance(crawler,BoardNoticeCrawler) else (1,None)
        report('running')
        def save(page, records):
            nonlocal completed,registered,new
            unique={r['url']:r for r in records if r['url'] not in seen}
            counts=register_crawl_records(sid,list(unique.values()))
            seen.update(unique);registered+=counts['registered'];new+=counts['new'];completed+=1
            report('running',current_page=page)
        head_boundary=bool(previous and history.known_before(sid,head,previous)) if head is not None else False
        if head is not None:save(1,head)
        if previous:
            # Sequential head scan: no speculative request for an already-known next page.
            if head_boundary:skipped=pages-1
            for page in range(2,pages+1) if not head_boundary else ():
                records=crawler._collect_post_records(None,page)
                boundary=history.known_before(sid,records,previous)
                save(page,records)
                if boundary:
                    skipped=pages-page
                    break
        elif isinstance(crawler,BoardNoticeCrawler):
            with ThreadPoolExecutor(max_workers=2) as executor:
                # Bounded in-flight requests instead of allocating a future for every page.
                pending={};next_page=2
                while next_page<=pages or pending:
                    while next_page<=pages and len(pending)<2:
                        pending[executor.submit(crawler._collect_post_records,None,next_page)]=next_page;next_page+=1
                    future=next(as_completed(pending));page=pending.pop(future)
                    save(page,future.result())
        else:save(1,[_single_document_record(crawler)])
        history.completed(sid,source_signature,pages)
        report('complete',duration_ms=round((time.perf_counter()-started)*1000))
    except Exception as error:
        report('failed',error=str(error),duration_ms=round((time.perf_counter()-started)*1000))
        raise
    return {'code':crawler.SOURCE_CODE,'name':crawler.SOURCE_NAME,'pages':pages,'pages_total':pages,
            'pages_completed':completed,'pages_skipped':skipped,'mode':mode,'notices':registered,'new':new,
            'duration_ms':round((time.perf_counter()-started)*1000),'status':'complete'}


def sync_notice_lists(source_kind='notice',source_codes=None,progress=None,force_full=False):
    started=time.perf_counter();selected=select_sources(source_kind,source_codes);results={}
    with ThreadPoolExecutor(max_workers=3) as executor:
        futures={executor.submit(_sync_source,c,progress,force_full):c for c in selected}
        for future in as_completed(futures):
            crawler=futures[future]
            try:result=future.result()
            except Exception as error:
                result={'code':crawler.SOURCE_CODE,'name':crawler.SOURCE_NAME,'status':'failed','error':str(error)}
                if progress:progress(result)
            results[crawler.SOURCE_CODE]=result
    ordered=[results[c.SOURCE_CODE] for c in selected]
    return {'ok':all(i['status']=='complete' for i in ordered),'source_kind':source_kind,'sources':ordered,
            'pages':sum(i.get('pages') or 0 for i in ordered),'notices':sum(i.get('notices',0) for i in ordered),
            'new':sum(i.get('new',0) for i in ordered),'duration_ms':round((time.perf_counter()-started)*1000)}
