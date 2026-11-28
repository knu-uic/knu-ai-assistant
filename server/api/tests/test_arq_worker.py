import asyncio

import pytest
import db.crawl_progress as crawl_progress

from workers.arq_worker import (
    NoticeCrawlStopped,
    WorkerSettings,
    _merge_crawl_progress,
    counseling_prepare,
    counseling_submit,
    keep_portal_session,
    poll_notices,
    scheduled_portal_keepalive,
    scheduled_poll_notices,
)
from workers import arq_worker


def test_crawl_progress_tracks_source_page_notice_and_attachment():
    progress = {"status": "processing", "sources": {}}
    updates = [
        {"event": "pages_planned", "source_code": "cse", "source_name": "컴퓨터공학과", "pages": [1]},
        {"event": "page_list", "source_code": "cse", "page": 1, "notices": [{"url": "https://example.test/1", "title": "장학 안내"}]},
        {"event": "notice_status", "source_code": "cse", "page": 1, "url": "https://example.test/1", "status": "processing", "stage": "첨부파일 처리 중", "attachments": [{"name": "guide.pdf", "status": "pending", "stage": "대기"}]},
        {"event": "attachment_status", "source_code": "cse", "page": 1, "url": "https://example.test/1", "attachment_name": "guide.pdf", "status": "complete", "stage": "완료", "size": 2048, "substeps": [{"key": "download", "label": "파일 다운로드", "status": "complete"}]},
        {"event": "notice_status", "source_code": "cse", "page": 1, "url": "https://example.test/1", "status": "complete", "stage": "저장 완료", "document_id": 17},
    ]

    for update in updates:
        _merge_crawl_progress(progress, update)

    source = progress["sources"]["cse"]
    page = source["pages"]["1"]
    notice = progress["notices"]["https://example.test/1"]
    attachment = notice["attachments"]["guide.pdf"]
    assert source["discovered"] == 1
    assert source["processed"] == 1
    assert source["saved"] == 1
    assert page["total"] == 1
    assert notice["document_id"] == 17
    assert attachment["status"] == "complete"
    assert attachment["size"] == 2048
    assert attachment["substeps"][0]["key"] == "download"
    assert notice["queue_order"] == 1
    assert progress["status"] == "processing"
    assert progress["discovered"] == 1
    assert progress["processed"] == 1
    assert progress["saved"] == 1

    # Re-listing the same page during resume must not inflate global totals.
    _merge_crawl_progress(progress, {
        "event": "notice_status",
        "source_code": "cse",
        "page": None,
        "url": "https://example.test/1",
        "title": "장학 안내",
        "status": "refining",
        "stage": "LLM 정제 중",
    })
    _merge_crawl_progress(progress, updates[1])
    _merge_crawl_progress(progress, {
        "event": "page_status",
        "source_code": "cse",
        "page": 1,
        "status": "processing",
        "discovered_increment": 1,
    })
    assert progress["discovered"] == 1
    assert len(progress["notices"]) == 1
    assert all("notices" not in p for p in progress["sources"]["cse"]["pages"].values())
    assert progress["notices"]["https://example.test/1"]["queue_order"] == 1


def test_crawl_queue_order_is_stable_across_pages_and_resume():
    progress = {"status": "processing", "sources": {}}
    first_page = {
        "event": "page_list", "source_code": "cse", "page": 1,
        "notices": [
            {"url": "https://example.test/1", "title": "첫 번째"},
            {"url": "https://example.test/2", "title": "두 번째"},
        ],
    }
    second_page = {
        "event": "page_list", "source_code": "cse", "page": 2,
        "notices": [{"url": "https://example.test/3", "title": "세 번째"}],
    }

    _merge_crawl_progress(progress, first_page)
    _merge_crawl_progress(progress, second_page)
    _merge_crawl_progress(progress, first_page)

    pages = progress["sources"]["cse"]["pages"]
    assert progress["notices"]["https://example.test/1"]["queue_order"] == 1
    assert progress["notices"]["https://example.test/2"]["queue_order"] == 2
    assert progress["notices"]["https://example.test/3"]["queue_order"] == 3


def test_legacy_hwp_progress_is_restored_as_substeps(monkeypatch):
    snapshot = {"sources": {"cse": {"pages": {"1": {"notices": {"url": {
        "attachments": {"guide.hwp": {
            "name": "guide.hwp", "status": "processing", "stage": "다운로드·추출 중",
        }}
    }}}}}}}
    monkeypatch.setattr(crawl_progress, "_legacy_hwp_evidence", lambda _name: {
        "original": "/tmp/guide.hwp", "extracted": 2, "analyzed": 0,
        "raster_total": 2, "analyzable_total": 2,
    })

    crawl_progress._restore_legacy_hwp_substeps(snapshot)

    steps = snapshot["sources"]["cse"]["pages"]["1"]["notices"]["url"]["attachments"]["guide.hwp"]["substeps"]
    assert [(step["key"], step["status"]) for step in steps] == [
        ("download", "complete"),
        ("document_structure", "complete"),
        ("internal_images", "complete"),
        ("image_analysis", "processing"),
    ]
    assert steps[-1]["completed"] == 1
    assert steps[-1]["total"] == 2


def test_completed_legacy_hwp_restores_all_substeps_as_complete(monkeypatch):
    attachment = {"name": "form.hwp", "status": "complete", "stage": "완료"}
    snapshot = {"sources": {"cse": {"pages": {"1": {"notices": {"url": {
        "attachments": {"form.hwp": attachment}
    }}}}}}}
    monkeypatch.setattr(crawl_progress, "_legacy_hwp_evidence", lambda _name: {
        "original": "/tmp/form.hwp", "extracted": 0, "analyzed": 0,
        "raster_total": 0, "analyzable_total": 0,
    })

    crawl_progress._restore_legacy_hwp_substeps(snapshot)

    assert all(step["status"] == "complete" for step in attachment["substeps"])


def test_worker_has_notice_polling_cron():
    jobs = WorkerSettings.cron_jobs
    job = next(job for job in jobs if job.coroutine is scheduled_poll_notices)
    assert job.coroutine is scheduled_poll_notices
    # 이전 실행 미종료 시 중복 발화 방지
    assert job.unique is True
    # 매시 정각에 runtime setting(1/6/12/24시간)을 확인한다.
    assert job.minute == {0}


def test_worker_has_portal_keepalive_cron():
    job = next(job for job in WorkerSettings.cron_jobs if job.coroutine is scheduled_portal_keepalive)

    assert job.unique is True
    assert job.minute == set(range(0, 60, 10))


def test_manual_notice_poll_is_registered():
    registered = next(item for item in WorkerSettings.functions if getattr(item, "name", "") == "poll_notices")
    assert registered.coroutine is poll_notices
    assert registered.timeout_s == 21600


def test_interruptible_ingest_terminates_child_as_soon_as_stop_is_requested(monkeypatch):
    terminated = []

    class Process:
        pid = 4321
        returncode = None

        def poll(self):
            return None

    class Redis:
        def exists(self, key):
            return key == "notice-crawl:stop"

        def lpop(self, _key):
            return None

        def delete(self, _key):
            pass

    process = Process()
    monkeypatch.setattr(arq_worker.subprocess, "Popen", lambda *_args, **_kwargs: process)
    monkeypatch.setattr(
        arq_worker,
        "_terminate_crawl_process",
        lambda value: terminated.append(value),
    )

    with pytest.raises(NoticeCrawlStopped):
        arq_worker._run_ingest_interruptible({}, Redis(), lambda _value: None, lambda _value: None)

    assert terminated == [process]


def test_notice_crawl_stop_is_a_clean_result(monkeypatch):
    writes = {}

    class AsyncRedis:
        async def set(self, key, value, **_kwargs):
            writes[key] = value
            return True

        async def delete(self, *keys):
            for key in keys:
                writes.pop(key, None)

    class SyncRedis:
        def set(self, key, value, **_kwargs):
            writes[key] = value

        def exists(self, key):
            return key == "notice-crawl:stop"

        def close(self):
            pass

    monkeypatch.setattr(arq_worker.redis_sync, "from_url", lambda _url: SyncRedis())
    monkeypatch.setattr(arq_worker, "save_crawl_progress", lambda _value: None)
    def run_ingest(*_args):
        raise NoticeCrawlStopped

    monkeypatch.setattr(arq_worker, "_run_ingest_interruptible", run_ingest)

    result = asyncio.run(poll_notices({"redis": AsyncRedis(), "job_id": "manual"}, {}))

    assert result["stopped"] is True
    assert '"status": "stopped"' in writes["notice-crawl:progress"]


def test_notice_crawl_pause_resumes_without_losing_progress(monkeypatch):
    monkeypatch.setattr("db.document_jobs.unfinished_count", lambda: 0)
    writes = []

    class AsyncRedis:
        async def set(self, *_args, **_kwargs):
            return True

        async def delete(self, *_keys):
            pass

        async def exists(self, _key):
            return False

        async def lindex(self, *_args):
            return None

    class SyncRedis:
        pause_checks = 0

        def set(self, _key, value, **_kwargs):
            writes.append(value)

        def exists(self, key):
            if key == "notice-crawl:stop":
                return False
            if key == "notice-crawl:pause":
                self.pause_checks += 1
                return self.pause_checks < 3
            return False

        def close(self):
            pass

    def run_ingest(_request, _redis, publish_progress, write_progress):
        notice = {"event": "notice_status", "source_code": "main_notice", "status": "complete"}
        publish_progress({**notice, "url": "https://example.test/first"})
        write_progress({"status": "paused", "phase": "paused"})
        write_progress({"status": "running", "phase": "details"})
        publish_progress({**notice, "url": "https://example.test/second"})
        return {"inserted": 2}

    monkeypatch.setattr(arq_worker.redis_sync, "from_url", lambda _url: SyncRedis())
    monkeypatch.setattr(arq_worker, "save_crawl_progress", lambda _value: None)
    monkeypatch.setattr(arq_worker, "_run_ingest_interruptible", run_ingest)

    result = asyncio.run(poll_notices({"redis": AsyncRedis(), "job_id": "manual"}, {}))

    snapshots = [__import__("json").loads(value) for value in writes]
    assert result == {"inserted": 2, "pending_documents": 0}
    paused = next(snapshot for snapshot in snapshots if snapshot["status"] == "paused")
    assert paused["processed"] == 1
    assert snapshots[-1]["status"] == "complete"
    assert snapshots[-1]["processed"] == 2
    assert set(snapshots[-1]["notices"]) == {"https://example.test/first", "https://example.test/second"}


def test_retry_keeps_the_persisted_notice_list(monkeypatch):
    monkeypatch.setattr("db.document_jobs.unfinished_count", lambda: 0)
    import copy

    request = {
        "mode": "range",
        "start_page": 1,
        "end_page": 1,
        "source_codes": ["cse_notice"],
    }
    previous = {
        "status": "interrupted",
        "request": request,
        "discovered": 18,
        "processed": 2,
        "saved": 2,
        "failed": 0,
        "sources": {
            "cse_notice": {
                "code": "cse_notice",
                "pages": {
                    "1": {
                        "page": 1,
                        "notices": {
                            "https://example.test/1": {
                                "url": "https://example.test/1",
                                "title": "복원할 공지",
                                "status": "ready",
                                "stage": "LLM 정제 대기",
                            }
                        },
                    }
                },
            }
        },
    }
    snapshots = []

    class AsyncRedis:
        async def set(self, *_args, **_kwargs):
            return True

        async def delete(self, *_keys):
            pass

    class SyncRedis:
        def set(self, *_args, **_kwargs):
            pass

        def exists(self, _key):
            return False

        def close(self):
            pass

    monkeypatch.setattr(arq_worker.redis_sync, "from_url", lambda _url: SyncRedis())
    monkeypatch.setattr(arq_worker, "load_crawl_progress", lambda: copy.deepcopy(previous))
    monkeypatch.setattr(
        arq_worker,
        "save_crawl_progress",
        lambda value: snapshots.append(copy.deepcopy(value)),
    )
    monkeypatch.setattr(
        arq_worker,
        "_run_ingest_interruptible",
        lambda *_args: {"inserted": 0},
    )

    asyncio.run(poll_notices({"redis": AsyncRedis(), "job_id": "resumed"}, request, True))

    running = next(value for value in snapshots if value["status"] == "running")
    assert running["discovered"] == 1
    assert running["processed"] == 0
    assert running["notices"][
        "https://example.test/1"
    ]["title"] == "복원할 공지"


def test_scheduled_poll_uses_recent_seven_day_scope(monkeypatch):
    received = []

    async def fake_poll(ctx, request):
        received.append((ctx, request))
        return {"ok": True}

    configured_request = {
        "mode": "range",
        "start_page": 2,
        "end_page": 4,
        "recent_days": 7,
        "source_codes": ["cse_notice"],
    }
    monkeypatch.setattr(arq_worker, "load_settings", lambda: {
        "crawl_enabled": True,
        "crawl_interval_hours": 1,
        "crawl_request": configured_request,
    })
    monkeypatch.setattr(arq_worker, "poll_notices", fake_poll)

    result = asyncio.run(arq_worker.scheduled_poll_notices({"job_id": "scheduled"}))

    assert result == {"ok": True}
    assert received[0][1] == configured_request


def test_scheduled_poll_skips_when_automatic_crawl_is_disabled(monkeypatch):
    called = False

    async def fake_poll(_ctx, _request):
        nonlocal called
        called = True

    monkeypatch.setattr(arq_worker, "load_settings", lambda: {"crawl_enabled": False, "crawl_interval_hours": 1})
    monkeypatch.setattr(arq_worker, "poll_notices", fake_poll)

    result = asyncio.run(arq_worker.scheduled_poll_notices({"job_id": "scheduled"}))

    assert result == {"skipped": True, "reason": "automatic_crawl_disabled"}
    assert called is False


def test_worker_registers_counseling_jobs():
    assert counseling_prepare in WorkerSettings.functions
    assert counseling_submit in WorkerSettings.functions
    assert keep_portal_session in WorkerSettings.functions


def test_scheduled_portal_keepalive_refreshes_each_stored_session(monkeypatch):
    calls = []

    monkeypatch.setattr(arq_worker, "portal_session_student_ids", lambda: ["20260001", "20260002"], raising=False)

    async def fake_keepalive(ctx, student_id):
        calls.append((ctx, student_id))
        return {"success": student_id == "20260001", "needs_reconnect": student_id == "20260002"}

    monkeypatch.setattr(arq_worker, "keep_portal_session", fake_keepalive)
    import api.sessions as sessions

    monkeypatch.setattr(sessions, "portal_session_student_ids", lambda: ["20260001", "20260002"])
    result = asyncio.run(arq_worker.scheduled_portal_keepalive({"job_id": "keepalive"}))

    assert calls == [
        ({"job_id": "keepalive"}, "20260001"),
        ({"job_id": "keepalive"}, "20260002"),
    ]
    assert result == {"refreshed": 1, "needs_reconnect": 1}


def test_keep_portal_session_persists_refreshed_state(monkeypatch):
    import api.sessions as sessions
    import sync.portal_auth as portal_auth

    saved = []
    monkeypatch.setattr(sessions, "load_portal_session", lambda _: {"cookies": ["old"]})
    monkeypatch.setattr(
        portal_auth, "refresh_portal_session", lambda _student_id, _state: {"cookies": ["fresh"]}
    )
    monkeypatch.setattr(sessions, "save_portal_session", lambda student_id, state: saved.append((student_id, state)))

    result = asyncio.run(arq_worker.keep_portal_session({}, "20260001"))

    assert result == {"success": True}
    assert saved == [("20260001", {"cookies": ["fresh"]})]


def test_exact_notice_callbacks_without_page_update_the_existing_row():
    progress = {"sources": {"main": {"pages": {"1": {"page": 1, "notices": {
        "url": {"url": "url", "status": "pending", "attachments": {}}
    }}}}}}
    for status in ("processing", "ready", "refining", "complete"):
        _merge_crawl_progress(progress, {"event": "notice_status", "source_code": "main",
            "url": "url", "page": None, "status": status})
    assert progress["processed"] == progress["saved"] == progress["discovered"] == 1
    pages = progress["sources"]["main"]["pages"]
    assert list(pages) == ["1"]
    assert progress["notices"]["url"]["status"] == "complete"
    assert all("notices" not in p for p in pages.values())


def test_old_duplicate_completed_and_ready_rows_are_reconciled():
    snapshot = {"status": "complete", "processed": 0, "saved": 0, "sources": {"main": {
        "pages": {"1": {"page": 1, "notices": {"url": {"status": "complete", "document_id": 42}}},
                  "None": {"page": None, "notices": {"url": {"status": "ready"}}}}}}}
    crawl_progress.normalize_notice_progress(snapshot)
    assert snapshot["processed"] == snapshot["saved"] == snapshot["discovered"] == 1
    pages = snapshot["sources"]["main"]["pages"]
    assert snapshot["notices"]["url"]["document_id"] == 42
    assert len(snapshot["notices"]) == 1
    assert all("notices" not in p for p in pages.values())
    crawl_progress.normalize_notice_progress(snapshot)
    assert snapshot["processed"] == 1


def test_url_identity_survives_unknown_and_changed_page_metadata():
    progress = {}
    _merge_crawl_progress(progress, {"event":"notice_status","source_code":"main","url":"url","page":None,"status":"processing"})
    state = progress["notices"]["url"]
    for page in (1, None, 2, None):
        _merge_crawl_progress(progress, {"event":"notice_status","source_code":"main","url":"url","page":page,"status":"refining"})
        assert progress["notices"]["url"] is state
        assert len(progress["notices"]) == 1
        assert progress["saved"] == 0  # Refinement is not a committed save.
    assert "page" not in state
    _merge_crawl_progress(progress, {"event":"notice_status","source_code":"main","url":"url","status":"complete","stage":"저장 완료"})
    assert progress["saved"] == 1
    for status in ("ready", "processing", "refining", None):
        _merge_crawl_progress(progress, {"event":"notice_status","source_code":"main","url":"url","status":status,"stage":"늦게 도착한 대기"})
        assert state["status"] == "complete" and state["stage"] == "저장 완료"
    assert progress["processed"] == progress["discovered"] == 1


def test_failed_url_can_retry_without_creating_another_state():
    progress = {}
    for status in ("processing", "failed", "processing", "complete"):
        _merge_crawl_progress(progress, {"event":"notice_status","source_code":"main","url":"url","status":status})
        assert len(progress["notices"]) == 1
        assert progress["notices"]["url"]["status"] == status
    assert progress["saved"] == 1 and progress["failed"] == 0


def test_completed_attachment_resumes_notice_by_url_without_board_page(monkeypatch):
    from db import document_jobs
    monkeypatch.setattr(document_jobs,'pending_ids',lambda:[])
    monkeypatch.setattr(document_jobs,'ready_notices',lambda:[('main_notice','https://example.test/notice')])
    calls=[]
    class Redis:
        async def exists(self,key):return False
        async def enqueue_job(self,*args,**kwargs):calls.append(args)
    asyncio.run(arq_worker.dispatch_document_analysis({'redis':Redis()}))
    assert calls==[('poll_notices',{'source_codes':['main_notice'],'notice_urls':['https://example.test/notice']})]


def test_failed_subprocess_marks_current_notice_once_and_keeps_completed_attachments():
    progress={'current_url':'active','notices':{},'sources':{},'failed':0}
    for url,status in [('done','complete'),('active','refining'),('queued','pending')]:
        _merge_crawl_progress(progress,{'event':'notice_status','source_code':'main','url':url,'status':status,'title':url})
    progress['notices']['active']['attachments']={'a.pdf':{'name':'a.pdf','status':'complete'}}
    for _ in range(2):
        _merge_crawl_progress(progress,{'status':'failed','phase':'failed','error':'embedding rejected'})
    assert progress['notices']['active']['status']=='failed'
    assert progress['notices']['active']['error']=='embedding rejected'
    assert progress['notices']['active']['attachments']['a.pdf']['status']=='complete'
    assert progress['notices']['done']['status']=='complete'
    assert progress['notices']['queued']['status']=='pending'
    assert progress['failed']==1
