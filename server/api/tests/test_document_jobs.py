import hashlib
import json
from pathlib import Path
import shutil

import psycopg
import pymupdf
import pytest

from test_database_assets import database
from db import document_jobs as jobs
from workers.document_analysis import run_step


def original():
    with pymupdf.open() as pdf:
        for number in range(1, 4):
            pdf.new_page(width=100, height=100).insert_text((10, 25), f"UNIT-{number}", fontsize=10)
        return pdf.tobytes()


def queued(database, name="notice.pdf"):
    url, sid, cid, folder = database
    notice = "https://example.test/queued"
    with psycopg.connect(url) as conn:
        conn.execute("INSERT INTO crawl_url_state(url,source_id,status,title) VALUES (%s,%s,'collecting','Queued') ON CONFLICT DO NOTHING", (notice, sid))
    data = original()
    with pytest.raises(jobs.DocumentPending) as captured:
        jobs.resolve_or_queue(data, name, "https://example.test/file", notice, folder)
    return captured.value.job_id, data


def test_db_resume_lost_cache_and_atomic_page_commit(database):
    job_id, data = queued(database)
    folder = database[3]
    first = jobs.claim(job_id)
    assert first and jobs.claim(job_id) is None
    run_step(job_id, first, assets_root=folder)
    assert jobs.load(job_id)["next_unit"] == 2
    shutil.rmtree(folder / "document-jobs")
    jobs.control(job_id, "pause")
    assert jobs.claim(job_id) is None
    jobs.control(job_id, "resume")
    for _ in range(3):
        token = jobs.claim(job_id)
        assert token
        run_step(job_id, token, assets_root=folder)
    assert [page["pageNumber"] for page in jobs.pages(job_id)] == [1, 2, 3]
    assert jobs.load(job_id)["state"] == "complete"
    with pytest.raises(RuntimeError, match="실행권"):
        jobs.save_page(job_id, first, 1, {}, 0)
    shutil.rmtree(folder / "document-jobs", ignore_errors=True)
    result = jobs.resolve_or_queue(data, "notice.pdf", "https://example.test/file", "https://example.test/queued", folder)
    assert "UNIT-3" in result["text"]
    assert result["document"]["page_count"] == 3




def test_retries_stop_and_expired_lease_cannot_write(database):
    job_id, _ = queued(database)
    token = jobs.claim(job_id)
    with psycopg.connect(database[0]) as conn:
        conn.execute("UPDATE document_analysis_job SET lease_until=now()-interval '1 second' WHERE job_id=%s", (job_id,))
    assert job_id in jobs.pending_ids()
    with pytest.raises(RuntimeError):
        jobs.save_page(job_id, token, 1, {}, 0)
    for attempt in range(3):
        token = jobs.claim(job_id)
        jobs.fail(job_id, token, "output cut off")
    assert jobs.load(job_id)["state"] == "failed" and jobs.load(job_id)["next_unit"] == 1
    assert jobs.pages(job_id) == [] and jobs.claim(job_id) is None
    jobs.control(job_id, "resume")
    assert jobs.claim(job_id)


def test_incomplete_output_never_enters_page_checkpoint(database,monkeypatch):
    from parsers import pdf_engine
    def broken(*a,**k):raise RuntimeError('Incomplete PDF extraction')
    monkeypatch.setattr(pdf_engine,'extract_page',broken)
    job_id, _ = queued(database)
    token = jobs.claim(job_id)
    with pytest.raises(RuntimeError, match="Incomplete PDF extraction"):
        run_step(job_id, token, assets_root=database[3])
    assert jobs.load(job_id)["next_unit"] == 1 and not jobs.pages(job_id)


def test_pause_does_not_release_a_running_page_early(database):
    first, _ = queued(database)
    second, _ = queued(database, "second.pdf")
    token = jobs.claim(first)
    jobs.control(first, "pause")
    assert jobs.claim(second) is None
    run_step(first, token, assets_root=database[3])
    assert jobs.load(first)["state"] == "paused" and jobs.claim(second)




def test_admin_job_status_and_control_use_durable_state(database,monkeypatch):
    monkeypatch.setenv("KNU_ADMIN_TOKEN", "document-jobs-test")
    from api.main import app
    from fastapi.testclient import TestClient
    job_id, _ = queued(database)
    client = TestClient(app,headers={"Authorization":"Bearer document-jobs-test"})
    status = client.get("/api/admin/document-jobs")
    assert status.status_code == 200 and status.json()["items"][0]["job_id"] == job_id
    assert "source_data" not in status.text
    response = client.post(f"/api/admin/document-jobs/{job_id}/control", json={"action": "pause"})
    assert response.status_code == 200 and jobs.load(job_id)["state"] == "paused"


def test_real_worker_subprocess_uses_page_jobs_and_schedules_notice_resume(database, monkeypatch):
    import asyncio
    import json
    import os
    import threading
    from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
    from unittest.mock import AsyncMock
    from workers.arq_worker import document_analysis_step
    calls = []
    class Probe(BaseHTTPRequestHandler):
        def log_message(self, *_): pass
        def do_POST(self):
            request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            calls.append(request)
            self.send_error(500, "Native PDF extraction must not call a VLM")
    server = ThreadingHTTPServer(("127.0.0.1", 0), Probe)
    thread = threading.Thread(target=server.serve_forever, daemon=True); thread.start()
    settings = Path(os.environ["KNU_MANAGER_SETTINGS_PATH"])
    settings.write_text(json.dumps({"vlm":{"provider":"lmstudio","model":"probe","base_url":f"http://127.0.0.1:{server.server_port}/v1"},"document_analysis":{"enabled":True}}))
    monkeypatch.setenv("VLM_TIMEOUT_SECONDS", "20")
    job_id, _ = queued(database)
    redis = AsyncMock(); redis.exists.return_value = False
    try:
        for _ in range(4):
            asyncio.run(document_analysis_step({"redis": redis}, job_id))
    finally:
        server.shutdown(); server.server_close(); thread.join()
    assert jobs.load(job_id)["state"] == "complete" and len(calls) == 0
    scheduled = [call.args for call in redis.enqueue_job.await_args_list]
    assert any(call[0] == "document_analysis_step" for call in scheduled)
    assert any(call[0] == "poll_notices" and call[1]["notice_urls"] == ["https://example.test/queued"] for call in scheduled)


def test_backup_retains_page_results_and_original_bytes(database):
    from tools import notice_transfer
    job_id, data = queued(database)
    run_step(job_id, jobs.claim(job_id), assets_root=database[3])
    archive = database[3] / "with-document-jobs.knudata"
    notice_transfer.create_archive(archive)
    notice_transfer.restore_archive(archive)
    assert bytes(jobs.load(job_id)["source_data"]) == data
    assert jobs.load(job_id)["next_unit"] == 2 and len(jobs.pages(job_id)) == 1
