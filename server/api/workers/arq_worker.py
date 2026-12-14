"""Arq 백그라운드 워커.

실행 (`server/api` 디렉터리에서, Redis 필요):
    arq workers.arq_worker.WorkerSettings

잡:
- poll_notices(cron): NOTICE_POLL_MINUTES 간격으로 공지 증분 수집(run_ingest).
  DB에 있는 글은 건너뛰므로 반복 실행 안전.
- portal_sync: 포털 로그인→시간표·성적·졸업정보 동기화. 비밀번호는 암호문으로
  받아 복호화해 쓰고 폐기. 진행 단계는 redis 키(portal-sync:step:{job_id})로 노출.
"""
import asyncio
import json
import os
import signal
import subprocess
import sys
import threading
import time
import uuid
from datetime import datetime, timezone

import redis as redis_sync
from arq import cron
from arq.connections import RedisSettings
from arq.worker import func

from config import PORTAL_SYNC_TIMEOUT_SECONDS, REDIS_URL
from api.runtime_settings import load_settings
from workers.notice_push import dispatch_notice_push, project_id as notice_push_project
from db.crawl_progress import load_crawl_progress, save_crawl_progress
from workers.crawl_control import (
    NOTICE_CRAWL_ACTIVE_KEY,
    NOTICE_CRAWL_PAUSE_KEY,
    NOTICE_CRAWL_PENDING_KEY,
    NOTICE_CRAWL_PROGRESS_KEY,
    NOTICE_CRAWL_STOP_KEY,
)
from workers.notice_download_queue import (
    dispatch_downloads,
    finish_downloads,
    first_download,
    release_download_reservation,
)

STEP_KEY_PREFIX = "portal-sync:step:"
STEP_TTL_SECONDS = 600


class NoticeCrawlStopped(Exception):
    """Raised inside the ingest thread when a user requests a clean stop."""


def _set_crawl_process_paused(process: subprocess.Popen, paused: bool) -> None:
    """Suspend/resume the isolated crawl process without losing its checkpoint."""
    if process.poll() is not None or os.name == "nt":
        return
    os.killpg(process.pid, signal.SIGSTOP if paused else signal.SIGCONT)


def _terminate_crawl_process(process: subprocess.Popen) -> None:
    """Terminate the crawl and every browser/converter process in its session."""
    if process.poll() is not None:
        return
    try:
        if os.name == "nt":
            process.terminate()
        else:
            # A paused process cannot handle SIGTERM until it is resumed.
            os.killpg(process.pid, signal.SIGCONT)
            os.killpg(process.pid, signal.SIGTERM)
        process.wait(timeout=2)
    except (ProcessLookupError, subprocess.TimeoutExpired):
        if process.poll() is None:
            if os.name == "nt":
                process.kill()
            else:
                os.killpg(process.pid, signal.SIGKILL)
            process.wait(timeout=2)


def _run_ingest_interruptible(
    crawl_request: dict | None,
    progress_redis,
    publish_progress,
    write_progress,
) -> dict:
    """Run ingestion out-of-process so a blocked local-model call is cancellable."""
    event_key = f"notice-crawl:events:{uuid.uuid4().hex}"
    command = [
        sys.executable,
        "-m",
        "workers.crawl_subprocess",
        event_key,
        json.dumps(crawl_request or {}, ensure_ascii=False),
    ]
    creationflags = (
        subprocess.CREATE_NEW_PROCESS_GROUP
        if os.name == "nt"
        else 0
    )
    process = subprocess.Popen(
        command,
        cwd=os.getcwd(),
        start_new_session=os.name != "nt",
        creationflags=creationflags,
    )
    result = None
    child_error = None
    paused = False
    resume_phase = "details"

    try:
        while process.poll() is None:
            if progress_redis.exists(NOTICE_CRAWL_STOP_KEY):
                raise NoticeCrawlStopped

            wants_pause = bool(progress_redis.exists(NOTICE_CRAWL_PAUSE_KEY))
            if wants_pause and not paused:
                _set_crawl_process_paused(process, True)
                paused = True
                write_progress({"status": "paused", "phase": "paused"})
            elif paused and not wants_pause:
                _set_crawl_process_paused(process, False)
                paused = False
                write_progress({"status": "running", "phase": resume_phase})

            raw_event = progress_redis.lpop(event_key)
            if raw_event:
                event = json.loads(
                    raw_event.decode() if isinstance(raw_event, bytes) else raw_event
                )
                kind = event.get("kind")
                value = event.get("value")
                if kind == "progress" and isinstance(value, dict):
                    if value.get("phase"):
                        resume_phase = value["phase"]
                    publish_progress(value)
                elif kind == "result":
                    result = value
                elif kind == "error":
                    child_error = value
            else:
                time.sleep(0.1)

        # Drain the final result/error written immediately before process exit.
        while True:
            raw_event = progress_redis.lpop(event_key)
            if not raw_event:
                break
            event = json.loads(
                raw_event.decode() if isinstance(raw_event, bytes) else raw_event
            )
            if event.get("kind") == "progress" and isinstance(event.get("value"), dict):
                publish_progress(event["value"])
            elif event.get("kind") == "result":
                result = event.get("value")
            elif event.get("kind") == "error":
                child_error = event.get("value")

        if child_error:
            message = child_error.get("message") if isinstance(child_error, dict) else child_error
            raise RuntimeError(f"crawl subprocess failed: {message}")
        if process.returncode != 0:
            raise RuntimeError(f"crawl subprocess exited with code {process.returncode}")
        if result is None:
            raise RuntimeError("crawl subprocess returned no result")
        return result
    finally:
        if paused:
            _set_crawl_process_paused(process, False)
        _terminate_crawl_process(process)
        progress_redis.delete(event_key)


def _merge_crawl_progress(progress: dict, update: dict) -> None:
    """All notice/attachment events update the same URL-keyed state."""
    from db.crawl_progress import normalize_notice_progress
    normalize_notice_progress(progress)
    event = update.get("event")
    code = str(update.get("source_code") or "")
    sources = progress.setdefault("sources", {})
    notices = progress.setdefault("notices", {})
    source = None
    if code:
        source = sources.setdefault(code, {"code": code, "name": update.get("source_name") or code,
            "status": "pending", "pages": {}})
        if update.get("source_name"):
            source["name"] = update["source_name"]
    def get_notice(url, fields):
        notice = notices.setdefault(url, {"url": url, "source_code": code,
            "source_name": source.get("name") or code, "title": fields.get("title") or "제목 확인 중",
            "status": "pending", "stage": "대기", "attachments": {},
            "queue_order": max((int(n.get("queue_order") or 0) for n in notices.values()), default=0) + 1})
        if not notice.get("queue_order"):
            notice["queue_order"] = max((int(n.get("queue_order") or 0) for n in notices.values()), default=0) + 1
        return notice
    if source is not None:
        if event == "pages_planned":
            source.update(status="listing", total_pages=len(update.get("pages") or []))
        elif event == "source_status":
            if "status" in update:
                source["status"] = update["status"]
        elif event in {"page_list", "page_status"}:
            number = update.get("page")
            page = source.setdefault("pages", {}).setdefault(str(number), {"page": number})
            if event == "page_list":
                page.update(status="listed", total=len(update.get("notices") or []))
                for item in update.get("notices") or []:
                    url = item["url"]
                    get_notice(url, item)
            else:
                for key in ("status", "processed", "saved", "failed"):
                    if key in update:
                        page[key] = update[key]
        elif event in {"notice_status", "attachment_status"} and update.get("url"):
            notice = get_notice(str(update["url"]), update)
            if event == "notice_status":
                # A late nonterminal callback cannot reopen an already stored URL.
                stale = notice.get("status") in {"complete", "skipped", "excluded"} and update.get("status") not in {"complete", "skipped", "excluded"}
                for key in ("title", "status", "stage", "error", "document_id"):
                    if update.get(key) is not None and not (stale and key in {"status", "stage", "error"}):
                        notice[key] = update[key]
                for attachment in update.get("attachments") or []:
                    notice.setdefault("attachments", {}).setdefault(attachment["name"], {
                        "name": attachment["name"], "status": attachment.get("status", "pending"),
                        "stage": attachment.get("stage", "대기")})
            else:
                name = str(update.get("attachment_name") or "첨부파일")
                attachment = notice.setdefault("attachments", {}).setdefault(name, {"name": name})
                for key in ("status", "stage", "error", "size", "substeps"):
                    if update.get(key) is not None:
                        late = attachment.get("status") == "complete" and update.get("status") not in {None, "complete"}
                        if not late:
                            attachment[key] = update[key]
    structural = {"event", "pages", "notices", "page", "url", "title", "source_code", "source_name",
        "attachments", "attachment_name", "document_id", "size", "substeps"}
    if event:
        structural.update({"status", "stage", "error"})
    for key, value in update.items():
        if key in structural:
            continue
        if key.endswith("_increment"):
            target = key.removesuffix("_increment")
            progress[target] = int(progress.get(target, 0)) + int(value)
        else:
            progress[key] = value
    if not event and update.get("status") == "failed":
        current = progress.get("notices", {}).get(progress.get("current_url"))
        if current and current.get("status") not in {"complete", "skipped", "excluded", "failed"}:
            current.update(status="failed", stage="처리 실패", error=str(update.get("error") or "수집 작업 실패"))
            progress["failed"] = int(progress.get("failed", 0)) + 1
            source = sources.get(current.get("source_code"))
            if source and source.get("status") == "processing":
                source.update(status="failed", failed=int(source.get("failed", 0)) + 1)
    normalize_notice_progress(progress)


def step_key(job_id: str) -> str:
    return f"{STEP_KEY_PREFIX}{job_id}"


async def portal_sync(ctx: dict, username: str, student_id: str, enc_password: str) -> dict:
    """포털 계정의 학적 데이터를 한 번 동기화한다."""
    from api.crypto import decrypt_secret
    from sync.knuis_sync import run_portal_sync

    job_id = ctx.get("job_id", "")
    # 진행 단계 기록은 sync 콜백(스레드)에서 일어나므로 sync redis 클라이언트 사용.
    r = redis_sync.from_url(REDIS_URL or "redis://localhost:6379")

    def on_step(msg: str) -> None:
        r.set(step_key(job_id), msg, ex=STEP_TTL_SECONDS)

    password = decrypt_secret(enc_password)
    try:
        result = await asyncio.to_thread(
            run_portal_sync, student_id, password, on_step=on_step
        )
    finally:
        del password  # 사용 즉시 참조 제거 (영속화 없음)

    r.close()
    return result


def _run_lms_sync_blocking(username: str, student_id: str, password: str | None, on_step) -> dict:
    """LMS 동기화 (sync, 스레드에서 실행).

    분기:
    - 비번 있음 → 로그인(브라우저)으로 세션 새로 발급·저장 → 동기화
    - 비번 없음 + 저장된 세션 있음 → 세션만으로 동기화 (브라우저 없음)
    - 비번 없음 + 세션 없음/만료 → needs_reconnect (앱이 비번 재제출)
    """
    import tempfile
    from pathlib import Path

    from sync.common import canvas_token_path
    from sync.lms_login import login_with_credentials
    from sync.lms_sync import run_lms_sync
    from api.sessions import load_session, save_session

    with tempfile.TemporaryDirectory() as tmp:
        state_path = Path(tmp) / "lms_storage_state.json"
        token_path = canvas_token_path(state_path)

        session = load_session(username)
        if session:
            state_path.write_text(session["storage_state"], encoding="utf-8")
            if session.get("canvas_token"):
                token_path.write_text(session["canvas_token"], encoding="utf-8")

        if password:
            on_step("LMS 로그인 중")
            login_with_credentials(student_id, password, state=str(state_path))

        if not state_path.exists():
            # 세션도 비번도 없음 — 앱에 재연결(비번 재제출) 요청
            return {"success": False, "needs_reconnect": True,
                    "message": "포털 재연결이 필요합니다."}

        try:
            result = run_lms_sync(student_id, state_path=state_path, on_step=on_step)
        except Exception as e:
            # 비번 없이 재사용한 세션이 만료된 경우 — 재연결 요청으로 안내
            if not password:
                return {"success": False, "needs_reconnect": True,
                        "message": "세션이 만료되었습니다. 다시 연결해주세요."}
            raise

        # 로그인으로 세션이 갱신됐으면 Redis에 저장 (다음 동기화는 비번 없이)
        if password and state_path.exists():
            token = token_path.read_text(encoding="utf-8") if token_path.exists() else None
            save_session(username, state_path.read_text(encoding="utf-8"), token)

        return result


async def lms_sync(ctx: dict, username: str, student_id: str, enc_password: str | None) -> dict:
    from api.crypto import decrypt_secret

    job_id = ctx.get("job_id", "")
    r = redis_sync.from_url(REDIS_URL or "redis://localhost:6379")

    def on_step(msg: str) -> None:
        r.set(step_key(job_id), msg, ex=STEP_TTL_SECONDS)

    password = decrypt_secret(enc_password) if enc_password else None
    try:
        return await asyncio.to_thread(
            _run_lms_sync_blocking, username, student_id, password, on_step
        )
    finally:
        if password:
            del password
        r.close()


def _refresh_lms_todo(student_id: str) -> str:
    from pathlib import Path
    from tempfile import TemporaryDirectory

    from api.sessions import load_canvas_token, load_portal_session, load_session
    from sync.common import canvas_token_path
    from sync.device_identity import SchoolSessionRejected
    from sync.lms_login import reuse_portal_login
    from sync.lms_sync import run_lms_sync

    session = load_session(f"portal:{student_id}")
    with TemporaryDirectory() as directory:
        state_path = Path(directory) / "lms_storage_state.json"
        token_path = canvas_token_path(state_path)
        credential = load_canvas_token(student_id)
        if credential:
            token_path.write_text(credential["token"], encoding="utf-8")
            if session:
                state_path.write_text(session["storage_state"], encoding="utf-8")
            try:
                run_lms_sync(student_id, state_path=state_path, require_linked_student=True)
                return "completed"
            except SchoolSessionRejected:
                token_path.unlink(missing_ok=True)
        if session:
            state_path.write_text(session["storage_state"], encoding="utf-8")
            if session.get("canvas_token"):
                token_path.write_text(session["canvas_token"], encoding="utf-8")
            try:
                run_lms_sync(student_id, state_path=state_path, require_linked_student=True)
                return "completed"
            except SchoolSessionRejected:
                token_path.unlink(missing_ok=True)
        storage_state = load_portal_session(student_id)
        if not storage_state or not reuse_portal_login(storage_state, state_path):
            return "needs_reconnect"
        try:
            run_lms_sync(student_id, state_path=state_path, require_linked_student=True)
        except SchoolSessionRejected:
            return "needs_reconnect"
    return "completed"


def _refresh_todo_source(student_id: str, source: str) -> str:
    from api.sessions import load_portal_session
    from api.todo_refresh import TODO_SOURCES, is_fresh, observed_at
    from db.lms import get_lms_todo_snapshot
    from db.users import get_user
    from sync.portal_auth import PortalLoginRejected
    from sync.portal_reports import sync_portal_reports

    if source not in TODO_SOURCES:
        raise ValueError("Unknown to-do source")
    snapshot = get_lms_todo_snapshot(student_id)
    if is_fresh(observed_at(snapshot, source)):
        return "completed"
    if snapshot is None and get_user(student_id) is None:
        return "needs_reconnect"
    if source == "lms":
        return _refresh_lms_todo(student_id)

    storage_state = load_portal_session(student_id)
    if not storage_state:
        return "needs_reconnect"
    try:
        sync_portal_reports(student_id, storage_state)
    except PortalLoginRejected:
        return "needs_reconnect"
    return "completed"


async def refresh_todo_source(ctx: dict, student_id: str, source: str) -> str:
    return await asyncio.to_thread(_refresh_todo_source, student_id, source)


async def counseling_prepare(
    ctx: dict, student_id: str, advisor: str | None = None, mode: str = "online",
    session_id: str | None = None,
) -> dict:
    from api.counseling_requests import with_portal_session
    from sync.counseling import prepare_online_counseling

    return await asyncio.to_thread(
        with_portal_session, student_id, session_id,
        lambda state: prepare_online_counseling(student_id, state, advisor, mode),
    )


async def counseling_submit(
    ctx: dict, student_id: str, advisor: str, mode: str, date: str | None, time_text: str | None,
    title: str, content: str, topics: list[str], session_id: str | None = None,
) -> dict:
    from api.counseling_requests import confirm_request, create_request

    if not session_id:
        return {"success": False, "needs_reconnect": True}

    def submit():
        draft = create_request(student_id, advisor, mode, date, time_text, title, content, topics)
        result = confirm_request(student_id, session_id, uuid.UUID(draft["confirmation_id"]))
        if result is None:
            return {"success": False, "status": "not_found"}
        return {**result, "success": result.get("submitted", False),
                "mode": mode, "advisor": advisor, "date": draft["date"], "time": draft["time"], "topics": topics}

    return await asyncio.to_thread(submit)


async def keep_portal_session(ctx: dict, student_id: str) -> dict:
    """Refresh an existing portal session without storing or using a password."""
    from api.sessions import load_portal_session, save_portal_session
    from sync.portal_auth import refresh_portal_session

    storage_state = await asyncio.to_thread(load_portal_session, student_id)
    if storage_state is None:
        return {"success": False, "needs_reconnect": True}
    refreshed_state = await asyncio.to_thread(
        refresh_portal_session, student_id, storage_state
    )
    if refreshed_state is None:
        return {"success": False, "needs_reconnect": True}
    await asyncio.to_thread(save_portal_session, student_id, refreshed_state)
    return {"success": True}


async def poll_notices(
    ctx: dict,
    crawl_request: dict | None = None,
    resume: bool = False,
    download_batch: dict | None = None,
) -> dict:
    redis = ctx.get("redis")
    job_id = ctx.get("job_id", "crawler")
    if redis is None:
        return await _collect_notices(None, job_id, crawl_request, resume, download_batch)
    if not await redis.set(NOTICE_CRAWL_ACTIVE_KEY, job_id, ex=25200, nx=True):
        if download_batch:
            await release_download_reservation(redis, job_id)
        return {"skipped": True, "reason": "already_running"}
    try:
        if download_batch:
            await release_download_reservation(redis, job_id)
            first = await first_download(redis)
            if not first or first["id"] != download_batch["id"]:
                return {"skipped": True, "reason": "already_processed"}
            await redis.delete(NOTICE_CRAWL_PAUSE_KEY, NOTICE_CRAWL_STOP_KEY)
        else:
            await redis.delete(NOTICE_CRAWL_PAUSE_KEY, NOTICE_CRAWL_STOP_KEY, NOTICE_CRAWL_PENDING_KEY)
        return await _collect_notices(redis, job_id, crawl_request, resume, download_batch)
    finally:
        await redis.delete(NOTICE_CRAWL_ACTIVE_KEY, NOTICE_CRAWL_PAUSE_KEY, NOTICE_CRAWL_STOP_KEY)
        try:
            await dispatch_downloads(redis)
        except Exception as error:
            print(f"대기 중인 공지 다운로드를 시작하지 못했습니다: {error}")


async def _collect_notices(redis, job_id, crawl_request, resume, download_batch) -> dict:
    # 크롤+임베딩은 sync·장시간 작업 → 워커 이벤트루프 비블로킹 위해 스레드에서.
    previous = (
        await asyncio.to_thread(load_crawl_progress)
        if resume or (crawl_request or {}).get("notice_urls")
        else {}
    )
    if previous.get("request") != (crawl_request or {}) or (not resume and previous.get("job_id") != job_id):
        previous = {}
    progress = {
        **previous,
        "job_id": download_batch["id"] if download_batch else job_id,
        "status": "running",
        "phase": "starting",
        "request": crawl_request or {},
        "resumable": False,
        "discovered": int(previous.get("discovered", 0)),
        "processed": int(previous.get("processed", 0)),
        "saved": int(previous.get("saved", 0)),
        "failed": int(previous.get("failed", 0)),
        "sources": previous.get("sources") or {},
        "started_at": previous.get("started_at") or datetime.now(timezone.utc).isoformat(),
    }
    if download_batch:
        for row in download_batch["rows"]:
            _merge_crawl_progress(progress, {"event": "notice_status", **row, "status": "pending", "stage": "수집 대기"})
    if resume:
        progress["resumed_at"] = datetime.now(timezone.utc).isoformat()
    progress.pop("error", None)
    progress.pop("result", None)
    progress_lock = threading.RLock()

    def write_progress(update: dict) -> None:
        with progress_lock:
            _merge_crawl_progress(progress, update)
            progress["updated_at"] = datetime.now(timezone.utc).isoformat()
            save_crawl_progress(progress)
            progress_redis.set(
                NOTICE_CRAWL_PROGRESS_KEY,
                json.dumps(progress, ensure_ascii=False),
            )

    def publish_progress(update: dict) -> None:
        write_progress(update)

    progress_redis = redis_sync.from_url(REDIS_URL or "redis://localhost:6379")
    batch_finished = False
    try:
        write_progress({})
        result = await asyncio.to_thread(
            _run_ingest_interruptible,
            crawl_request,
            progress_redis,
            publish_progress,
            write_progress,
        )
        from db.document_jobs import unfinished_count
        pending_documents = await asyncio.to_thread(unfinished_count)
        result["pending_documents"] = pending_documents
        write_progress({
            "status": "waiting_documents" if pending_documents else "complete",
            "phase": "document_analysis" if pending_documents else "complete",
            "resumable": False,
            "result": result,
        })
        batch_finished = True
        print(f"📥 공지 폴링 결과: {result}")
        return result
    except NoticeCrawlStopped:
        result = {
            "stopped": True,
            "processed": progress.get("processed", 0),
            "saved": progress.get("saved", 0),
            "failed": progress.get("failed", 0),
        }
        write_progress({
            "status": "stopped",
            "phase": "stopped",
            "resumable": True,
            "result": result,
        })
        batch_finished = True
        print(f"⏹️ 공지 수집 중지: {result}")
        return result
    except BaseException as exc:
        write_progress({
            "status": "stopped" if isinstance(exc, asyncio.CancelledError) else "failed",
            "phase": "stopped" if isinstance(exc, asyncio.CancelledError) else "failed",
            "resumable": True,
            "error": "" if isinstance(exc, asyncio.CancelledError) else str(exc),
        })
        batch_finished = not isinstance(exc, asyncio.CancelledError)
        raise
    finally:
        progress_redis.close()
        if redis is not None and download_batch and batch_finished:
            await finish_downloads(redis, download_batch["id"])


async def scheduled_poll_notices(ctx: dict) -> dict:
    """매시 확인하되 설정된 1/6/12/24시간 경계에서만 수집한다."""
    from datetime import datetime, timezone

    settings = load_settings()
    if not settings["crawl_enabled"]:
        return {"skipped": True, "reason": "automatic_crawl_disabled"}
    interval = settings["crawl_interval_hours"]
    hour = datetime.now(timezone.utc).hour
    if hour % interval:
        return {"skipped": True, "interval_hours": interval}
    return await poll_notices(ctx, settings["crawl_request"])


async def dispatch_manual_notice_downloads(ctx: dict) -> dict:
    return {"dispatched": await dispatch_downloads(ctx["redis"])}


async def scheduled_portal_keepalive(ctx: dict) -> dict:
    """Refresh every stored portal session sequentially to cap browser usage."""
    from api.sessions import portal_session_student_ids

    results = []
    for student_id in await asyncio.to_thread(portal_session_student_ids):
        results.append(await keep_portal_session(ctx, student_id))
    return {
        "refreshed": sum(result.get("success", False) for result in results),
        "needs_reconnect": sum(result.get("needs_reconnect", False) for result in results),
    }


async def document_analysis_step(ctx: dict, job_id: str) -> dict:
    """Bounded subprocess work; the next page is an independent ARQ job."""
    from db import document_jobs
    token = await asyncio.to_thread(document_jobs.claim, job_id)
    if not token:
        return {"skipped": True}
    process = subprocess.Popen([sys.executable, "-m", "workers.document_analysis", job_id, token],
                               start_new_session=os.name != "nt")
    try:
        started = time.monotonic()
        while process.poll() is None:
            if time.monotonic() - started > 2100:
                raise TimeoutError("첨부 분석 단계 실행 제한 시간 초과")
            await asyncio.sleep(1)
        if process.returncode:
            # The child records ordinary errors. Record hard exits as well;
            # fail() ignores a lease already released by the child.
            await asyncio.to_thread(document_jobs.fail, job_id, token, f"분석 프로세스 종료 코드 {process.returncode}")
    except BaseException as error:
        if os.name == "nt" and process.poll() is None:
            import psutil
            try:
                for child in psutil.Process(process.pid).children(recursive=True):
                    child.kill()
            except psutil.Error:
                pass
        _terminate_crawl_process(process)
        await asyncio.to_thread(document_jobs.fail, job_id, token, str(error) or type(error).__name__)
        raise
    finally:
        _terminate_crawl_process(process)
        if os.name != "nt":
            try:
                # A hard child crash may leave its renderer in the original
                # process group even though the group leader already exited.
                os.killpg(process.pid, signal.SIGTERM)
            except ProcessLookupError:
                pass
    await dispatch_document_analysis(ctx)
    return {"job_id": job_id}


async def dispatch_document_analysis(ctx: dict) -> dict:
    """Recover work after Redis loss/worker restart from the authoritative DB."""
    from db import document_jobs
    redis = ctx.get("redis")
    if redis is None:
        return {"queued": 0}
    ids = await asyncio.to_thread(document_jobs.pending_ids)
    # Only one document operation executes at a time (DB lease). Dispatch a
    # short window so an 800-page document cannot fill Redis with 800 jobs.
    for job_id in ids[:2]:
        await redis.enqueue_job("document_analysis_step", job_id, _job_id="document-step:" + job_id + ":" + str(uuid.uuid4()))
    ready = await asyncio.to_thread(document_jobs.ready_notices)
    if ready and not await redis.exists(NOTICE_CRAWL_ACTIVE_KEY):
        code, notice_url = ready[0]
        await redis.enqueue_job("poll_notices", {"source_codes": [code], "notice_urls": [notice_url]}, _job_id="document-notice:" + str(uuid.uuid4()))
    return {"queued": min(len(ids), 2)}


class WorkerSettings:
    # 크롤링은 대용량 첨부·재시도를 포함하므로 포털 동기화(3분)와 다른 timeout을 쓴다.
    functions = [portal_sync, lms_sync, refresh_todo_source, counseling_prepare, counseling_submit, keep_portal_session,
                 func(poll_notices, timeout=21600), func(document_analysis_step, timeout=2150), dispatch_document_analysis]
    # 포털 동기화는 Playwright 동시 실행 RAM 피크 제한 — 워커당 잡 2개까지
    max_jobs = 2
    job_timeout = PORTAL_SYNC_TIMEOUT_SECONDS
    # 완료 결과 보존 2분 — 폴링 클라이언트가 읽을 시간. 지나면 같은 유저 재동기화 가능
    keep_result = 120
    cron_jobs = [
        cron(
            scheduled_poll_notices,
            minute={0},
            # 이전 실행이 안 끝났으면 다음 발화를 건너뜀 — 크롤 중복 실행 방지
            unique=True,
            timeout=21600,
        ),
        cron(scheduled_portal_keepalive, minute=set(range(0, 60, 10)), unique=True),
        cron(dispatch_document_analysis, minute=set(range(60)), unique=True, timeout=60),
        cron(dispatch_manual_notice_downloads, second={0, 10, 20, 30, 40, 50}, unique=True, timeout=20),
        *([cron(dispatch_notice_push, second={0, 30}, unique=True, timeout=160)] if notice_push_project() else []),
    ]
    redis_settings = RedisSettings.from_dsn(REDIS_URL or "redis://localhost:6379")
