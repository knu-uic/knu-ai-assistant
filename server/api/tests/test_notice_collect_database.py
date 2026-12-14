"""Queue/refresh/checkpoint checks against an isolated PostgreSQL database."""
from uuid import uuid4
import asyncio
import shutil
import subprocess
import tempfile
import time

from arq.connections import ArqRedis
from redis import Redis
from redis.exceptions import ConnectionError
import psycopg
import pytest
from psycopg.types.json import Jsonb
from fastapi.testclient import TestClient
from test_database_assets import database
from db import documents,crawl_progress,document_jobs
from interfaces.http import admin
from api.main import app


@pytest.fixture
def download_queue(monkeypatch):
    server = shutil.which("redis-server")
    if server is None:
        pytest.skip("redis-server is required for queue integration tests")
    with tempfile.TemporaryDirectory(prefix="knu-redis-", dir="/tmp") as folder:
        socket_path = f"{folder}/redis.sock"
        with subprocess.Popen(
            [server, "--port", "0", "--unixsocket", socket_path, "--save", "", "--appendonly", "no"],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        ) as process, Redis(unix_socket_path=socket_path) as client:
            try:
                for _ in range(100):
                    try:
                        if client.ping():
                            break
                    except ConnectionError:
                        time.sleep(0.02)
                else:
                    pytest.fail("Test Redis did not start")

                async def get_pool():
                    return ArqRedis(unix_socket_path=socket_path)

                monkeypatch.setattr(admin, "get_arq_pool", get_pool)
                yield client, get_pool
            finally:
                process.terminate()
                process.wait(timeout=5)


def test_scholarship_feed_enables_source_download(database, monkeypatch):
    from types import SimpleNamespace
    from crawlers.registry import academic_sources
    from crawlers.sites.academic.scholarship import SCHOLARSHIP_CRAWLERS

    crawler = SCHOLARSHIP_CRAWLERS["scholarship_info"]
    monkeypatch.setenv("KNU_ADMIN_TOKEN", "scholarship-feed-test")
    monkeypatch.setattr(admin, "load_settings", lambda: {"crawl_enabled": False})
    monkeypatch.setattr(admin, "rebuild_status", lambda: {"state": "idle"})
    queued = []

    class Redis:
        async def exists(self, key):
            return False

        async def set(self, *args, **kwargs):
            return True

        async def enqueue_job(self, name, request, _job_id):
            queued.append((name, request))
            return SimpleNamespace(job_id=_job_id)

    async def redis():
        return Redis()

    monkeypatch.setattr(admin, "get_arq_pool", redis)
    headers = {"Authorization": "Bearer scholarship-feed-test"}
    with TestClient(app) as client:
        all_items = client.get("/api/admin/notices/feed?source_kind=academic", headers=headers).json()["items"]
        assert {item["source_code"] for item in all_items} == {source["code"] for source in academic_sources()}
        assert all(item["kind"] == "registry" for item in all_items)
        notice_items = client.get("/api/admin/notices/feed?source_kind=notice", headers=headers).json()["items"]
        assert not {item["source_code"] for item in notice_items} & {source["code"] for source in academic_sources()}
        feed = client.get("/api/admin/notices/feed?source_kind=academic&academic_type=guide", headers=headers)
        item = next(item for item in feed.json()["items"] if item["url"] == crawler.config.page_url)
        assert item["collection_scope"] == "source" and item["collectable"] is True
        assert feed.json()["total"] == 1
        assert client.get("/api/admin/notices/feed", params={
            "source_kind": "academic", "q": "장학", "source_codes": ["cse_curriculum"],
        }, headers=headers).json()["total"] == 0
        with psycopg.connect(database[0]) as conn:
            assert conn.execute("SELECT count(*) FROM source WHERE kind='academic'").fetchone()[0] == 0
        response = client.post("/api/admin/crawl/run", headers=headers, json={"source_codes": [item["source_code"]]})
        assert response.status_code == 200
    assert len(queued) == 1
    name, request = queued[0]
    assert name == "poll_notices"
    assert request["source_codes"] == [crawler.SOURCE_CODE] and request["notice_urls"] == []


def test_scholarship_refresh_updates_one_saved_guide(database, monkeypatch):
    from types import SimpleNamespace
    from crawlers.sites.academic.scholarship import SCHOLARSHIP_CRAWLERS
    from pipelines import ingest

    crawler = SCHOLARSHIP_CRAWLERS["scholarship_info"]
    body = "기존 장학 안내"

    def school_page(url, **kwargs):
        assert url == crawler.config.page_url
        return SimpleNamespace(
            text=f"<h2>장학안내</h2><article><p>{body}</p></article>",
            raise_for_status=lambda: None,
        )

    monkeypatch.setattr(crawler.session, "get", school_page)
    monkeypatch.setattr(ingest, "init_db", lambda: None)
    monkeypatch.setattr(ingest, "embed_document_chunks", lambda **kwargs: [])
    monkeypatch.setenv("KNU_ADMIN_TOKEN", "guide-refresh-test")
    headers = {"Authorization": "Bearer guide-refresh-test"}
    feed_url = "/api/admin/notices/feed?source_kind=academic&academic_type=guide"
    options = {"source_codes": [crawler.SOURCE_CODE]}

    assert ingest.run_ingest(options)["inserted"] == 1
    with TestClient(app) as client:
        feed = client.get(feed_url, headers=headers).json()
        assert feed["total"] == 1
        [item] = feed["items"]
        assert item["kind"] == "stored"
        detail_url = f"/api/admin/notices/{item['id']}"
        detail = client.get(detail_url, headers=headers).json()
        assert detail["source_code"] == crawler.SOURCE_CODE
        assert detail["collection_scope"] == "source"
        assert body in detail["body_content"]

        body = "변경된 장학 안내"
        assert ingest.run_ingest(options)["inserted"] == 1
        updated = client.get(detail_url, headers=headers).json()
        assert body in updated["body_content"]

        def unavailable(**kwargs):
            raise RuntimeError("embedding service unavailable")

        monkeypatch.setattr(ingest, "embed_document_chunks", unavailable)
        body = "아직 저장되지 않은 본문"
        with pytest.raises(RuntimeError, match="embedding service unavailable"):
            ingest.run_ingest(options)
        assert client.get(detail_url, headers=headers).json()["body_content"] == updated["body_content"]


def test_exact_checkpoint_sql_never_restores_other_notices(database):
    dsn,sid,_,_=database
    documents.register_crawl_records(sid,[{'url':'https://example.test/a','title':'A','_crawl_page':2},{'url':'https://example.test/b','title':'B','_crawl_page':3}])
    with psycopg.connect(dsn) as conn:
        for url in ('https://example.test/a','https://example.test/b'):
            conn.execute("UPDATE crawl_url_state SET status='collected',checkpoint=%s WHERE url=%s",(Jsonb({'url':url,'title':url}),url))
    assert [i['url'] for i in documents.load_crawl_checkpoints(sid,('https://example.test/a',))]==['https://example.test/a']
    assert len(documents.load_crawl_checkpoints(sid))==2
    assert list(documents.registered_detail_urls(sid,('https://example.test/a','arbitrary')))==['https://example.test/a']
    assert documents.registered_detail_urls(sid+100,('https://example.test/a',))=={}


def test_http_click_persists_queue_and_refresh_reports_the_same_target(database, monkeypatch, download_queue):
    from workers.crawl_control import NOTICE_CRAWL_ACTIVE_KEY, NOTICE_CRAWL_PENDING_KEY
    from workers import arq_worker
    from workers.notice_download_queue import pending_downloads

    redis, get_pool = download_queue
    with psycopg.connect(database[0]) as conn:
        conn.execute("TRUNCATE crawl_run_state")
    monkeypatch.setattr(crawl_progress, "sync_pool", documents.sync_pool)
    monkeypatch.setenv("KNU_ADMIN_TOKEN", "single-notice-test")
    monkeypatch.setattr(admin, "load_settings", lambda: {"crawl_enabled": False})
    monkeypatch.setattr(admin, "rebuild_status", lambda: {"state": "idle"})
    sid = documents.upsert_source("cse_notice", "학과 공지", "notice", None, "https://example.test")
    first, second, third = ("https://example.test/" + name for name in "abc")
    documents.register_crawl_records(sid, [
        {"url": first, "title": "A"}, {"url": second, "title": "B"}, {"url": third, "title": "C"},
    ])
    headers = {"Authorization": "Bearer single-notice-test"}
    payload = {"url": first, "source_code": "cse_notice"}
    with TestClient(app) as client:
        assert client.post("/api/admin/notices/collect", json=payload).status_code == 401
        response = client.post("/api/admin/notices/collect", headers=headers, json=payload)
        assert response.status_code == 202
        status = client.get("/api/admin/crawl/status", headers=headers).json()
        assert status["pending"] and status["run"]["job_id"] == response.json()["job_id"]
        assert status["run"]["request"]["notice_urls"] == [first]

        first_job = redis.get(NOTICE_CRAWL_PENDING_KEY)
        assert first_job and redis.zrange("arq:queue", 0, -1) == [first_job]
        redis.set(NOTICE_CRAWL_ACTIVE_KEY, first_job)
        redis.delete(NOTICE_CRAWL_PENDING_KEY)
        second_response = client.post("/api/admin/notices/collect", headers=headers, json={**payload, "url": second})
        assert second_response.status_code == 202 and second_response.json()["accepted_count"] == 1
        duplicate = client.post("/api/admin/notices/collect", headers=headers, json=payload)
        assert duplicate.json()["accepted_count"] == 0
        assert duplicate.json()["already_queued_urls"] == [first]
        selection = client.post("/api/admin/notices/collect-batch", headers=headers, json={
            "items": [{**payload, "url": second}, {**payload, "url": third}],
        })
        assert selection.status_code == 202
        assert selection.json()["accepted_count"] == 1
        assert selection.json()["already_queued_urls"] == [second]
        status = client.get("/api/admin/crawl/status", headers=headers).json()
        assert status["active"]
        assert list(status["run"]["notices"]) == [first, second, third]
        assert status["run"]["notices"][second]["stage"] == "수집 대기"
        assert redis.zrange("arq:queue", 0, -1) == [first_job]
        assert client.post("/api/admin/notices/collect", headers=headers, json={**payload, "source_code": "unknown"}).status_code == 422

    calls = []
    def ingest(request, *_):
        calls.append(request["notice_urls"])
        return {"inserted": 0}

    monkeypatch.setattr(arq_worker, "_run_ingest_interruptible", ingest)
    socket_path = redis.connection_pool.connection_kwargs["path"]
    monkeypatch.setattr(arq_worker, "REDIS_URL", f"unix://{socket_path}")

    async def process_in_order():
        async with await get_pool() as connection:
            await connection.delete(NOTICE_CRAWL_ACTIVE_KEY)
            job_id = first_job.decode()
            for expected in (first, second, third):
                job = next(job for job in await connection.queued_jobs() if job.job_id == job_id)
                assert job.args[0]["notice_urls"] == [expected]
                await arq_worker.poll_notices({"redis": connection, "job_id": job_id}, *job.args)
                reservation = await connection.get(NOTICE_CRAWL_PENDING_KEY)
                job_id = reservation.decode() if reservation else None
            assert await pending_downloads(connection) == []
            assert calls == [[first], [second], [third]]

    asyncio.run(process_in_order())


def test_attachment_retry_only_resumes_selected_notice(database):
    dsn,sid,_,_=database
    documents.register_crawl_records(sid,[{'url':'https://example.test/a','title':'A'},{'url':'https://example.test/b','title':'B'}])
    with psycopg.connect(dsn) as conn:
        for index,url in enumerate(('https://example.test/a','https://example.test/b')):
            conn.execute("""INSERT INTO document_analysis_job(job_id,identity,notice_url,filename,source_url,source_sha256,source_data,analysis_identity,phase,state)
                VALUES(%s,%s,%s,'a.pdf','https://example.test/file',%s,%s,%s,'pages','failed')""",
                (uuid4(),str(index)*64,url,'0'*64,b'pdf','0'*64))
    document_jobs.resume_notice('https://example.test/a')
    with psycopg.connect(dsn) as conn:
        assert dict(conn.execute('SELECT notice_url,state FROM document_analysis_job').fetchall())=={'https://example.test/a':'queued','https://example.test/b':'failed'}


def test_delete_saved_notice_clears_its_progress_and_keeps_it_collectable(database, monkeypatch):
    dsn, _, notice_id, _ = database
    url = "https://example.test/notice"
    other_url = "https://example.test/other"
    monkeypatch.setattr(crawl_progress, "sync_pool", documents.sync_pool)
    crawl_progress.save_crawl_progress({
        "status": "complete",
        "notices": {
            url: {"status": "complete", "document_id": notice_id, "attachments": {"poster.png": {"status": "complete"}}},
            other_url: {"status": "failed", "stage": "다운로드 실패"},
        },
    })

    assert documents.delete_stored_document(notice_id)["deleted_id"] == notice_id
    progress = crawl_progress.load_crawl_progress()
    assert list(progress["notices"]) == [other_url]
    assert (progress["saved"], progress["failed"], progress["discovered"]) == (0, 1, 1)
    with psycopg.connect(dsn) as conn:
        assert conn.execute("SELECT status, checkpoint, stage FROM crawl_url_state WHERE url=%s", (url,)).fetchone() == (
            "discovered", None, None,
        )
        assert conn.execute("SELECT content_id FROM content WHERE url=%s", (url,)).fetchone() is None


def test_progress_persists_only_one_url_state_across_save_reload_and_late_callbacks(database,monkeypatch):
    from workers.arq_worker import _merge_crawl_progress
    dsn,_,_,_=database
    monkeypatch.setattr(crawl_progress,'sync_pool',documents.sync_pool)
    progress={'status':'running','sources':{'main':{'pages':{
        '1':{'page':1,'notices':{'url':{'url':'url','status':'ready'}}},
        'None':{'page':None,'notices':{'url':{'url':'url','status':'processing'}}}}}}}
    for status,page in [('refining',None),('refining',2),('complete',None)]:
        _merge_crawl_progress(progress,{'event':'notice_status','source_code':'main','url':'url','page':page,'status':status})
    progress['status']='complete'
    crawl_progress.save_crawl_progress(progress)
    loaded=crawl_progress.load_crawl_progress()
    _merge_crawl_progress(loaded,{'event':'notice_status','source_code':'main','url':'url','page':None,'status':'ready'})
    crawl_progress.save_crawl_progress(loaded)
    with psycopg.connect(dsn) as conn:
        raw=conn.execute('SELECT snapshot FROM crawl_run_state WHERE singleton=true').fetchone()[0]
    assert list(raw['notices'])==['url']
    assert raw['notices']['url']['status']=='complete'
    assert 'page' not in raw['notices']['url']
    assert raw['processed']==raw['discovered']==raw['saved']==1
    assert all('notices' not in page for page in raw['sources']['main']['pages'].values())
    assert crawl_progress.load_crawl_progress()==raw


def test_board_position_column_removed_but_document_page_provenance_retained(database):
    dsn,_,_,_=database
    with psycopg.connect(dsn) as conn:
        columns={row[0] for row in conn.execute("SELECT column_name FROM information_schema.columns WHERE table_name='crawl_url_state'")}
        assert 'page_number' not in columns
        assert conn.execute("SELECT count(*) FROM information_schema.columns WHERE table_name='content_chunk' AND column_name='provenance'").fetchone()[0]==1
    documents.register_crawl_records(database[1],[{'url':'https://example.test/no-page','title':'공지'}])
    documents.mark_crawl_url_stage('https://example.test/no-page','collecting','수집 중')
    assert documents.registered_detail_urls(database[1],['https://example.test/no-page'])=={'https://example.test/no-page':{'title':'공지','stored':False,'is_pinned':False}}


def test_registered_notice_history_updates_only_selected_urls(database, monkeypatch):
    from datetime import date

    dsn, sid, _, _ = database
    monkeypatch.setattr(documents, "notice_today", lambda: date(2026, 12, 9))
    pinned, old, other = [f"https://example.test/{name}" for name in ("pinned", "old", "other")]
    posted = date(2024, 5, 27)
    documents.register_crawl_records(sid, [
        {"url": pinned, "posted_at": posted, "is_pinned": True},
        {"url": old, "posted_at": posted},
        {"url": other, "posted_at": posted},
    ])
    documents.insert_document(sid, pinned, "고정 공지", "본문", "장학", posted_at=posted)
    documents.insert_document(sid, other, "다른 공지", "본문", "장학", posted_at=posted, is_pinned=True)
    documents.archive_documents()
    documents.reconcile_registered_notice_history([pinned])
    documents.insert_document(sid, old, "개별 저장 공지", "본문", "장학", apply_registered_notice_history=True)

    with psycopg.connect(dsn) as conn:
        result = conn.execute("""
            SELECT url, posted_at, is_pinned, archived_at IS NOT NULL, archive_reason
            FROM content WHERE url = ANY(%s)
        """, ([pinned, old, other],)).fetchall()
    assert {url: fields for url, *fields in result} == {
        pinned: [posted, True, False, None],
        old: [posted, False, True, "notice_history"],
        other: [posted, True, False, None],
    }


def test_batch_http_uses_one_job_and_real_registered_pairs_with_persisted_progress(database,monkeypatch,download_queue):
    redis, _ = download_queue
    dsn,_,_,_=database
    monkeypatch.setattr(crawl_progress,'sync_pool',documents.sync_pool)
    monkeypatch.setenv('KNU_ADMIN_TOKEN','batch-db-test')
    monkeypatch.setattr(admin,'load_settings',lambda:{'crawl_enabled':False})
    monkeypatch.setattr(admin,'rebuild_status',lambda:{'state':'idle'})
    main=documents.upsert_source('main_notice','학교 공지','notice','공통','https://example.test')
    cse=documents.upsert_source('cse_notice','컴공 공지','notice','컴퓨터공학과','https://example.test')
    documents.register_crawl_records(main,[{'url':'https://example.test/a','title':'A'},
                                         {'url':'https://example.test/done','title':'완료'}])
    documents.register_crawl_records(cse,[{'url':'https://example.test/b','title':'B'}])
    with psycopg.connect(dsn) as conn:
        category=conn.execute('SELECT category_id FROM category ORDER BY category_id LIMIT 1').fetchone()[0]
        conn.execute("INSERT INTO content(source_id,content_type,url,title,category_id,content) VALUES(%s,'notice','https://example.test/done','완료',%s,'원문')",(main,category))
    assert documents.registered_detail_urls(main,['https://example.test/done'])['https://example.test/done']['stored']
    with TestClient(app) as client:
        response=client.post('/api/admin/notices/collect-batch',headers={'Authorization':'Bearer batch-db-test'},json={'items':[
            {'url':'https://example.test/a','source_code':'main_notice'},
            {'url':'https://example.test/b','source_code':'cse_notice'},
            {'url':'https://example.test/done','source_code':'main_notice'},
        ]})
    assert response.status_code==202,response.text
    assert response.json()['accepted_count']==2 and response.json()['already_stored_urls']==['https://example.test/done']
    assert redis.zcard('arq:queue') == 1
    with TestClient(app) as client:
        progress=client.get('/api/admin/crawl/status',headers={'Authorization':'Bearer batch-db-test'}).json()['run']
    assert progress['request']['notice_urls']==['https://example.test/a','https://example.test/b']
    assert list(progress['notices'])==['https://example.test/a','https://example.test/b']
    assert [item['queue_order'] for item in progress['notices'].values()]==[1,2]
