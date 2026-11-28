"""Actual DB progress persistence; deterministic crawlers, no public network requests."""
from threading import Event
import time
import psycopg
import pytest
from test_database_assets import database
from pipelines import list_sync as pipeline
from db import list_sync as jobs,documents
from crawlers.methods.board_notice import BoardNoticeCrawler


class Board(BoardNoticeCrawler):
    def __init__(self,code,kind,gate=None,fail=False):
        self.SOURCE_CODE=code;self.SOURCE_NAME=code;self.KIND=kind
        self.DEPARTMENT=None;self.BASE_URL='https://example.test';self.gate=gate;self.fail=fail
    def collect_list_head(self):return self.detect_total_pages(),self._collect_post_records(None,1)
    def detect_total_pages(self):return 2
    def _collect_post_records(self,_,page):
        if page==2 and self.gate:assert self.gate.wait(8)
        if page==2 and self.fail:raise RuntimeError('page 2 fixture failure')
        return [{'url':f'https://example.test/{self.SOURCE_CODE}/pinned','title':'고정'},
                {'url':f'https://example.test/{self.SOURCE_CODE}/{page}','title':f'목록 {page}'}]


@pytest.fixture
def setup(database,monkeypatch):
    with psycopg.connect(database[0]) as conn:conn.execute('TRUNCATE notice_list_sync_state')
    gate=Event();notice=Board('test_notice','notice',gate);academic=Board('test_academic','academic')
    monkeypatch.setattr(pipeline,'CRAWLERS',[notice,academic]);monkeypatch.setattr(jobs,'CRAWLERS',[notice,academic])
    yield database,gate,notice,academic
    gate.set()
    wait(lambda:jobs.status()['status'] not in {'running','queued'})


def wait(predicate):
    until=time.monotonic()+10
    while time.monotonic()<until:
        if predicate():return
        time.sleep(.025)
    raise AssertionError('job did not reach expected state')


def test_progress_survives_a_fresh_status_reader_and_blocks_duplicate_start(setup):
    database,gate,_,_=setup
    started=jobs.start('notice')
    wait(lambda:jobs.status().get('pages_completed')==1)
    progress=jobs.status()
    assert progress['status']=='running' and progress['notices']==2 and progress['pages_total']==2
    # A new DB connection sees the committed page, before the whole job finishes.
    with psycopg.connect(database[0]) as conn:
        snapshot=conn.execute('SELECT snapshot FROM notice_list_sync_state').fetchone()[0]
        assert snapshot['notices']==2
        assert conn.execute("SELECT count(*) FROM crawl_url_state").fetchone()[0]==2
    duplicate=jobs.start('academic')
    assert duplicate['already_running'] and duplicate['id']==started['id']
    gate.set();wait(lambda:jobs.status()['status']=='complete')
    final=jobs.status()
    assert final['notices']==3 and final['new']==3 and final['pages_completed']==2
    assert [s['code'] for s in final['sources']]==['test_notice']
    jobs.start('academic',['test_academic']);wait(lambda:jobs.status()['status']=='complete')
    assert jobs.status()['source_kind']=='academic'
    assert [s['code'] for s in jobs.status()['sources']]==['test_academic']


def test_partial_failure_retains_already_registered_pages(setup):
    _,gate,notice,_=setup;notice.fail=True
    jobs.start('notice');wait(lambda:jobs.status().get('pages_completed')==1)
    gate.set();wait(lambda:jobs.status()['status']=='partial')
    result=jobs.status()
    assert result['notices']==2 and result['pages_completed']==1 and result['sources_failed']==1
    assert 'fixture failure' in result['sources'][0]['error']


def test_dead_worker_is_interrupted_instead_of_permanently_running(setup):
    from psycopg.types.json import Jsonb
    database,_,_,_=setup
    with psycopg.connect(database[0]) as conn:
        conn.execute('INSERT INTO notice_list_sync_state(singleton,snapshot) VALUES(true,%s)',
                     (Jsonb({'id':'dead','status':'running','sources':[]}),))
    assert jobs.status()['status']=='interrupted'
    assert jobs.status()['status']=='interrupted'


def test_actual_http_start_and_refresh_restore_the_same_database_job(setup,monkeypatch):
    from fastapi.testclient import TestClient
    from api.main import app
    from interfaces.http import admin
    _,gate,_,_=setup
    monkeypatch.setenv('KNU_ADMIN_TOKEN','list-sync-test')
    class Redis:
        async def exists(self,key):return 0
    async def redis():return Redis()
    monkeypatch.setattr(admin,'get_arq_pool',redis)
    headers={'Authorization':'Bearer list-sync-test'}
    with TestClient(app) as client:
        assert client.get('/api/admin/notices/sync-list').status_code==401
        assert client.post('/api/admin/notices/sync-list',headers=headers,json={'source_kind':'notice','source_codes':['test_academic']}).status_code==422
        response=client.post('/api/admin/notices/sync-list',headers=headers,json={'source_kind':'notice'})
        assert response.status_code==202
        wait(lambda:jobs.status().get('pages_completed')==1)
        first=client.get('/api/admin/notices/sync-list',headers=headers).json()
        refreshed=client.get('/api/admin/notices/sync-list',headers=headers).json()
        assert first['id']==refreshed['id']==response.json()['id']
        assert refreshed['status']=='running' and refreshed['notices']==2
        gate.set();wait(lambda:jobs.status()['status']=='complete')


class ChangingBoard(BoardNoticeCrawler):
    def __init__(self,pages):
        self.SOURCE_CODE='changing';self.SOURCE_NAME='증분 검증';self.KIND='notice'
        self.DEPARTMENT=None;self.BASE_URL='https://example.test';self.pages=pages;self.calls=[]
    def collect_list_head(self):return self.detect_total_pages(),self._collect_post_records(None,1)
    def detect_total_pages(self):return len(self.pages)
    def _collect_post_records(self,_,page):
        self.calls.append(page)
        value=self.pages[page-1]
        if isinstance(value,Exception):raise value
        return [{'url':'https://example.test/'+v.lstrip('*'),'title':v,'is_pinned':v.startswith('*')} for v in value]


def test_repeat_reads_only_latest_page_and_explicit_full_reads_every_page(setup):
    board=ChangingBoard([['*pin','a','b'],['*pin','c','d'],['*pin','e','f']])
    first=pipeline._sync_source(board)
    assert sorted(board.calls)==[1,2,3] and first['new']==7
    board.calls=[];second=pipeline._sync_source(board)
    assert board.calls==[1] and second['new']==0 and second['pages_skipped']==2
    board.calls=[];pipeline._sync_source(board,force_full=True)
    assert sorted(board.calls)==[1,2,3]


def test_new_posts_are_read_until_successful_old_frontier(setup):
    board=ChangingBoard([['*pin','a','b'],['*pin','c','d'],['*pin','e','f']])
    pipeline._sync_source(board)
    board.calls=[];board.pages=[['*pin','new1','new2'],['*pin','a','b'],['*pin','c','d'],['*pin','e','f']]
    result=pipeline._sync_source(board)
    assert board.calls==[1,2] and result['new']==2 and result['pages_skipped']==2


def test_pinned_only_page_does_not_end_incremental_scan(setup):
    board=ChangingBoard([['*pin','a'],['b'],['c']]);pipeline._sync_source(board)
    board.calls=[];board.pages=[['*pin'],['new'],['c']]
    result=pipeline._sync_source(board)
    assert board.calls==[1,2,3] and result['new']==1


def test_failed_incremental_run_does_not_turn_partial_urls_into_stop_boundary(setup):
    board=ChangingBoard([['a'],['b'],['c'],['d']]);pipeline._sync_source(board)
    board.pages=[['new1'],['new2'],RuntimeError('retry page 3'),['d']]
    with pytest.raises(RuntimeError):pipeline._sync_source(board)
    board.calls=[];board.pages=[['new1'],['new2'],['new3'],['d']]
    result=pipeline._sync_source(board)
    assert board.calls==[1,2,3,4] and result['new']==1


def test_known_urls_without_a_successful_baseline_still_require_full_scan(setup):
    board=ChangingBoard([['a'],['b'],['c']])
    sid=documents.upsert_source(board.SOURCE_CODE,board.SOURCE_NAME,'notice',None,board.BASE_URL)
    documents.register_crawl_records(sid,[{'url':'https://example.test/a','title':'a'}])
    pipeline._sync_source(board)
    assert sorted(board.calls)==[1,2,3]


def test_upgrade_reuses_a_previously_completed_full_sync(setup):
    from datetime import datetime,timezone
    from pathlib import Path
    from psycopg.types.json import Jsonb
    database,*_=setup
    board=ChangingBoard([['a'],['b'],['c']]);pipeline._sync_source(board)
    with psycopg.connect(database[0]) as conn:
        conn.execute('DELETE FROM notice_list_sync_checkpoint')
        conn.execute('''INSERT INTO notice_list_sync_state(singleton,snapshot) VALUES(true,%s)
            ON CONFLICT(singleton) DO UPDATE SET snapshot=EXCLUDED.snapshot''',
            (Jsonb({'id':'old-full','status':'complete','finished_at':datetime.now(timezone.utc).isoformat(),
              'sources':[{'code':'changing','status':'complete','pages_total':3,'pages_completed':3}]}),))
        conn.execute((Path(__file__).resolve().parents[1]/'migrations/028_list_sync_checkpoint.sql').read_text())
    board.calls=[];result=pipeline._sync_source(board)
    assert board.calls==[1] and result['pages_skipped']==2
