"""Exact collection must never fall back to a board-wide crawl."""
import asyncio
import json
from contextlib import asynccontextmanager
from types import SimpleNamespace
from unittest.mock import Mock
import pytest
from fastapi import HTTPException
from interfaces.http import admin

@pytest.fixture
def queue(monkeypatch):
    import crawlers
    calls=[]; snapshots=[]
    state={'row':('공지','게시판',False), 'active':False, 'reserved':True, 'job':True}
    class Conn:
        async def execute(self,sql,args):
            calls.append(('select',args));return self
        async def fetchone(self): return state['row']
        async def fetchall(self): return state.get('rows', [])
    @asynccontextmanager
    async def connection(): yield Conn()
    pending_batches = []
    class Redis:
        async def exists(self,key): return state['active']
        async def set(self,*args,**kwargs):return state['reserved']
        async def delete(self,*args):calls.append(('delete',args))
        async def eval(self, script, key_count, *keys_and_args):
            from workers import notice_download_queue
            if script == notice_download_queue._ADD:
                assert key_count == 2
                batch = json.loads(keys_and_args[-1])
                pending = {row['url'] for group in pending_batches for row in group['rows']}
                duplicate = [row['url'] for row in batch['rows'] if row['url'] in pending]
                batch['rows'] = [row for row in batch['rows'] if row['url'] not in pending]
                if batch['rows']:
                    pending_batches.append(batch)
                return json.dumps({'count':len(batch['rows']),'duplicate':duplicate})
            assert script == notice_download_queue._RELEASE_PENDING
            return await self.delete(keys_and_args[0])
        async def lindex(self, _key, index):
            return json.dumps(pending_batches[index]) if index < len(pending_batches) else None
        async def enqueue_job(self,*args,**kwargs):
            calls.append(('enqueue',args,kwargs))
            return SimpleNamespace(job_id=kwargs['_job_id']) if state['job'] else None
    async def redis():return Redis()
    monkeypatch.setattr(admin,'pool',SimpleNamespace(connection=connection))
    monkeypatch.setattr(admin,'get_arq_pool',redis)
    monkeypatch.setattr(admin,'load_settings',lambda:{'crawl_enabled':False})
    monkeypatch.setattr(admin,'rebuild_status',lambda:{'state':'idle'})
    monkeypatch.setattr(admin,'load_crawl_progress',lambda:{'status':'complete'})
    monkeypatch.setattr(admin,'save_crawl_progress',snapshots.append)
    monkeypatch.setattr(admin, 'reconcile_registered_notice_history', lambda urls: calls.append(('history', list(urls))))
    monkeypatch.setattr(crawlers,'CRAWLERS',[SimpleNamespace(SOURCE_CODE='cse_notice',crawl_detail=lambda:None)])
    return state,calls,snapshots

def run():
    return asyncio.run(admin.collect_notice(admin.CollectNoticeRequest(url='https://school.test/a',source_code='cse_notice')))

def test_registered_notice_queues_only_its_url_and_persists_pending(queue):
    _,calls,snapshots=queue;result=run()
    args=next(c[1] for c in calls if c[0]=='enqueue')
    assert args[0]=='poll_notices'
    assert args[1]['notice_urls']==['https://school.test/a']
    assert args[1]['source_codes']==['cse_notice']
    assert args[3]['id']==result['job_id']
    assert [row['url'] for row in args[3]['rows']]==['https://school.test/a']
    assert not snapshots

def test_unregistered_request_never_enqueues(queue):
    state,calls,_=queue;state['row']=None
    with pytest.raises(HTTPException) as error:run()
    assert error.value.status_code==404
    assert not any(c[0]=='enqueue' for c in calls)

def test_existing_stored_notice_does_not_download_again(queue):
    state,calls,_=queue;state['row']=('공지','게시판',True)
    assert run()['already_stored']
    assert not any(c[0]=='enqueue' for c in calls)
    assert ('history', ['https://school.test/a']) in calls

def test_enqueue_failure_keeps_the_fifo_request_and_releases_reservation(queue):
    state,calls,snapshots=queue;state['job']=False
    result=run()
    assert result['accepted_count']==1
    assert not snapshots
    assert any(c[0]=='delete' for c in calls)
    duplicate=run()
    assert duplicate['accepted_count']==0 and duplicate['already_queued_urls']==['https://school.test/a']


@pytest.mark.parametrize("source_code", ["cse_curriculum", "scholarship_info"])
def test_academic_registry_row_queues_only_its_source(queue, monkeypatch, source_code):
    import crawlers
    from crawlers.sites.academic import ACADEMIC_CRAWLER_MAP
    crawler=ACADEMIC_CRAWLER_MAP[source_code]
    monkeypatch.setattr(crawlers,'CRAWLERS',[crawler])
    _,calls,snapshots=queue
    result=asyncio.run(admin.collect_notice(admin.CollectNoticeRequest(url=crawler.config.page_url,source_code=source_code)))
    request=next(c[1][1] for c in calls if c[0]=='enqueue')
    assert request['source_codes']==[source_code] and request['notice_urls']==[]
    assert list(snapshots[0]['notices'])==[crawler.config.page_url]
    assert result['request']['notice_urls']==[]


@pytest.mark.parametrize("source_code", ["cse_curriculum", "scholarship_info"])
def test_academic_source_rejects_unrelated_url(queue, monkeypatch, source_code):
    import crawlers
    from crawlers.sites.academic import ACADEMIC_CRAWLER_MAP
    monkeypatch.setattr(crawlers,'CRAWLERS',[ACADEMIC_CRAWLER_MAP[source_code]])
    _,calls,_=queue
    with pytest.raises(HTTPException) as error:
        asyncio.run(admin.collect_notice(admin.CollectNoticeRequest(url='https://school.test/other',source_code=source_code)))
    assert error.value.status_code==422 and not any(c[0]=='enqueue' for c in calls)

def test_unregistered_exact_url_is_not_sent_to_crawler(monkeypatch):
    from pipelines import ingest
    monkeypatch.setattr('db.document_jobs.resume_notice',lambda url:None)
    crawler=Mock();crawler.SOURCE_CODE='cse_notice';stages=[];saved=[]
    monkeypatch.setattr(ingest,'mark_crawl_url_stage',lambda *args:stages.append(args))
    crawler.crawl_detail.return_value={'url':'known'}
    result=list(ingest._resume_detail_urls(crawler,['known','other'],{},saved.append,
        registered={'known':{'title':'공지','is_pinned':True}}))
    assert [i['url'] for i in result]==['known'];assert '_crawl_page' not in result[0]
    crawler.crawl_detail.assert_called_once()
    assert crawler.crawl_detail.call_args.args==('known',);assert stages[0][0]=='known'
    assert crawler.crawl_detail.call_args.kwargs["is_pinned"] is True

def test_exact_run_filters_other_checkpoints_and_does_not_visit_list(monkeypatch):
    from pipelines import ingest
    from db import documents
    crawler=SimpleNamespace(SOURCE_CODE='cse_notice',SOURCE_NAME='공지',KIND='notice',DEPARTMENT='공통',BASE_URL='test',detect_total_pages=Mock(),collect_pinned_urls=Mock(),crawling=Mock())
    monkeypatch.setattr(ingest,'CRAWLERS',[crawler]);monkeypatch.setattr(ingest,'init_db',lambda:None)
    monkeypatch.setattr(ingest,'upsert_source',lambda **kw:1)
    requested=[]
    monkeypatch.setattr(ingest,'load_crawl_checkpoints',lambda sid,urls:requested.append(urls) or [{'url':'wanted'},{'url':'other'}])
    monkeypatch.setattr(ingest,'load_crawl_detail_checkpoints',lambda sid,urls:{})
    monkeypatch.setattr(documents,'registered_detail_urls',lambda sid,urls:{'wanted':{'title':'공지'}})
    monkeypatch.setattr(documents,'is_editorial_protected',lambda url:False)
    refined=[]
    monkeypatch.setattr(ingest,'mark_crawl_url_failed',lambda *args:None)
    monkeypatch.setattr(ingest,'mark_crawl_url_stage',lambda *args:None)
    monkeypatch.setattr(ingest,'refine',lambda values:refined.extend(values) or [])
    monkeypatch.setattr(ingest,'clear_extraction_review',lambda *args:None)
    monkeypatch.setattr(ingest,'sync_pinned_urls',lambda *args:pytest.fail('global pinned update'))
    monkeypatch.setattr(ingest,'archive_documents',lambda **kw:pytest.fail('global archive'))
    result=ingest.run_ingest({'source_codes':['cse_notice'],'notice_urls':['wanted']})
    assert requested==[('wanted',)]
    assert [item['url'] for item in refined]==['wanted']
    crawler.crawling.assert_not_called();crawler.detect_total_pages.assert_not_called();crawler.collect_pinned_urls.assert_not_called()
    assert result['crawled']==1


def batch_sources(monkeypatch):
    import crawlers
    monkeypatch.setattr(crawlers, 'CRAWLERS', [SimpleNamespace(
        SOURCE_CODE=code, KIND='notice', crawl_detail=lambda: None)
        for code in ('cse_notice', 'main_notice')])


def batch(items):
    return asyncio.run(admin.collect_notices(admin.CollectNoticesRequest(items=items)))


def test_mixed_boards_form_one_job_and_preserve_selection_order(queue, monkeypatch):
    batch_sources(monkeypatch)
    state,calls,snapshots=queue
    state['rows']=[('https://school.test/b','main_notice','B','학교',False),
                   ('https://school.test/a','cse_notice','A','컴공',False)]
    result=batch([{'url':'https://school.test/a','source_code':'cse_notice'},
                  {'url':'https://school.test/b','source_code':'main_notice'},
                  {'url':'https://school.test/a','source_code':'cse_notice'}])
    jobs=[call for call in calls if call[0]=='enqueue']
    assert len(jobs)==1 and result['accepted_count']==2
    assert jobs[0][1][1]['notice_urls']==['https://school.test/a','https://school.test/b']
    assert jobs[0][1][1]['source_codes']==['cse_notice','main_notice']
    assert [row['title'] for row in jobs[0][1][3]['rows']]==['A','B']
    assert not snapshots


@pytest.mark.parametrize('stored_flags', [(True,False),(True,True)])
def test_already_stored_items_are_never_queued_again(queue, monkeypatch, stored_flags):
    batch_sources(monkeypatch)
    state,calls,_=queue
    state['rows']=[('https://school.test/a','cse_notice','A','컴공',stored_flags[0]),
                   ('https://school.test/b','main_notice','B','학교',stored_flags[1])]
    result=batch([{'url':'https://school.test/a','source_code':'cse_notice'},
                  {'url':'https://school.test/b','source_code':'main_notice'}])
    assert result['accepted_count']==int(not stored_flags[1])
    jobs=[call for call in calls if call[0]=='enqueue']
    if stored_flags[1]:assert not jobs
    else:assert jobs[0][1][1]['notice_urls']==['https://school.test/b']


@pytest.mark.parametrize('rows', [[], [('https://school.test/a','main_notice','A','학교',False)]])
def test_missing_or_mismatched_registered_pairs_reject_the_whole_batch(queue, monkeypatch, rows):
    batch_sources(monkeypatch)
    state,calls,_=queue;state['rows']=rows
    with pytest.raises(HTTPException) as error:
        batch([{'url':'https://school.test/a','source_code':'cse_notice'}])
    assert error.value.status_code==404
    assert not any(call[0]=='enqueue' for call in calls)


@pytest.mark.parametrize('change', [{'active':True},{'reserved':False}])
def test_busy_batches_do_not_create_duplicate_jobs(queue, monkeypatch, change):
    batch_sources(monkeypatch)
    state,calls,_=queue;state.update(change)
    state['rows']=[('https://school.test/a','cse_notice','A','컴공',False)]
    result=batch([{'url':'https://school.test/a','source_code':'cse_notice'}])
    assert result['accepted_count']==1
    duplicate=batch([{'url':'https://school.test/a','source_code':'cse_notice'}])
    assert duplicate['accepted_count']==0 and not any(call[0]=='enqueue' for call in calls)


def test_batch_rejects_conflicting_sources_for_the_same_url():
    with pytest.raises(ValueError):
        admin.CollectNoticesRequest(items=[{'url':'same','source_code':'cse_notice'},
                                          {'url':'same','source_code':'main_notice'}])


def test_batch_is_authenticated_and_does_not_accept_empty_items(monkeypatch):
    from api.main import app
    from fastapi.testclient import TestClient
    monkeypatch.setenv('KNU_ADMIN_TOKEN','batch-test')
    with TestClient(app) as client:
        assert client.post('/api/admin/notices/collect-batch',json={'items':[]}).status_code==401
        assert client.post('/api/admin/notices/collect-batch',json={'items':[]},headers={'Authorization':'Bearer batch-test'}).status_code==422


def test_resuming_batch_preserves_completed_progress_and_original_request(queue, monkeypatch):
    batch_sources(monkeypatch)
    state,calls,snapshots=queue
    state['rows']=[('a','cse_notice','A','컴공',True),('b','main_notice','B','학교',False)]
    request=admin.CrawlRunRequest(source_codes=['cse_notice','main_notice'],notice_urls=['a','b'])
    previous={'status':'stopped','saved':1,'request':request.model_dump(),
              'notices':{'a':{'url':'a','status':'complete','title':'A','queue_order':1}}}
    monkeypatch.setattr(admin,'load_crawl_progress',lambda:previous)
    asyncio.run(admin._enqueue_manual_crawl(request,resume=True))
    assert snapshots[0]['saved']==1 and snapshots[0]['notices']['a']['status']=='complete'
    assert snapshots[0]['notices']['b']['queue_order']==2
    assert snapshots[0]['request']==request.model_dump()
    assert next(c[1] for c in calls if c[0]=='enqueue')[2] is True


def test_completed_exact_urls_are_skipped_before_downloading_on_resume(monkeypatch):
    from pipelines import ingest
    from db import documents
    source=SimpleNamespace(SOURCE_CODE='cse_notice',SOURCE_NAME='공지',KIND='notice',DEPARTMENT='공통',BASE_URL='test',detect_total_pages=Mock(),crawling=Mock(),crawl_detail=Mock())
    monkeypatch.setattr(ingest,'CRAWLERS',[source]);monkeypatch.setattr(ingest,'init_db',lambda:None)
    monkeypatch.setattr(ingest,'upsert_source',lambda **kw:1)
    monkeypatch.setattr(ingest,'load_crawl_checkpoints',lambda *a:[])
    monkeypatch.setattr(ingest,'load_crawl_detail_checkpoints',lambda *a:{})
    monkeypatch.setattr(documents,'registered_detail_urls',lambda *a:{'done':{'title':'완료','stored':True}})
    refreshed = []
    monkeypatch.setattr(documents, 'reconcile_registered_notice_history', refreshed.extend)
    events=[]
    result=ingest.run_ingest({'source_codes':['cse_notice'],'notice_urls':['done']},on_progress=events.append)
    assert result['skipped']==1 and result['crawled']==0
    assert refreshed == ['done']
    assert any(event.get('url')=='done' and event.get('status')=='skipped' for event in events)
    source.crawling.assert_not_called();source.crawl_detail.assert_not_called()
