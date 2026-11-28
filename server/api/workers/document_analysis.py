"""Native Office objects, or one durable PDF phase, per subprocess."""
from __future__ import annotations

import os
from pathlib import Path
import time

from api.asset_files import ASSETS_ROOT
from db import document_jobs as jobs


def run_step(job_id, token, *, assets_root=None):
    import pymupdf
    from extractors.office_render import render_office, attach_view
    root = Path(assets_root or ASSETS_ROOT)
    page_root = root / "document-jobs" / str(job_id) / "analysis"
    job = jobs.load(job_id)
    if str(job["lease_token"]) != token or job["state"] not in {"processing", "paused"}:
        return
    if job["analysis_identity"] != jobs.analysis_identity(job['filename']):
        jobs.control(job_id, "pause")
        raise RuntimeError("문서 추출 버전이 변경됐습니다. 서로 다른 추출 결과를 한 문서에 섞지 않습니다. 새 수집으로 다시 분석하세요.")
    if Path(job['filename']).suffix.lower() in {'.doc','.docx','.ppt','.pptx','.xls','.xlsx'}:
        from extractors.office import read_office
        result=read_office(bytes(job['source_data']),job['filename'],root)
        jobs.finish_native(job_id,token,result)
        return
    if job["phase"] == "render":
        rendered = render_office(bytes(job["source_data"]), job["filename"], root, use_cache=False)
        jobs.save_view(job_id, token, rendered)
    elif job["phase"] == "pages":
        view = jobs.stage_view(job, root)
        started = time.monotonic()
        with pymupdf.open(view) as pdf:
            if len(pdf) != job["unit_count"]:
                raise ValueError("저장된 화면 수가 페이지 체크포인트와 다릅니다.")
            from extractors.pdf_document import read_page
            from parsers.pdf_structure import analyze_pdf_structure
            structure=analyze_pdf_structure(bytes(job['source_data']))
            result=read_page(pdf,job['next_unit'],job['filename'],job['source_sha256'],page_root,
                structure=structure,figure_offset=job['figure_count'],use_cache=False)
        if result["status"] == "failed":
            error = RuntimeError("; ".join(result["errors"]))
            # Re-running the same incomplete OCR output cannot repair its source.
            error.retryable = False
            raise error
        jobs.save_page(job_id, token, job["next_unit"], result, time.monotonic() - started)
    elif job["phase"] == "assemble":
        pages = jobs.pages(job_id)
        expected = list(range(1, job["unit_count"] + 1))
        actual = [p.get("pageNumber") or p.get("slideNumber") for p in pages]
        if actual != expected:
            raise ValueError("완료한 페이지 번호에 누락 또는 중복이 있습니다.")
        from extractors.pdf_document import assemble
        result=assemble(pages,job['filename'],job['source_sha256'])
        if job.get("render_info"):
            rendered = {**job["render_info"], "storage_path": str(jobs.stage_view(job, root))}
            attach_view(result, rendered, job["filename"])
        jobs.finish(job_id, token, result)
        import shutil
        shutil.rmtree(root / "document-jobs" / str(job_id), ignore_errors=True)


def main():
    import sys
    import threading
    # The ARQ parent starts its own process group. If that parent disappears,
    # terminate this operation and its converter rather than leave an orphan.
    parent = os.getppid()
    def watch():
        while True:
            time.sleep(1)
            if os.getppid() != parent:
                if os.name != "nt":
                    import signal
                    os.killpg(os.getpgid(0), signal.SIGKILL)
                else:
                    import psutil
                    for child in psutil.Process().children(recursive=True):
                        try:
                            child.kill()
                        except psutil.Error:
                            pass
                os._exit(1)
    threading.Thread(target=watch, daemon=True).start()
    job_id, token = sys.argv[1:3]
    try:
        run_step(job_id, token)
    except Exception as error:
        jobs.fail(job_id, token, f"{type(error).__name__}: {error}",
                  retryable=getattr(error, "retryable", True))
        raise


if __name__ == "__main__":
    main()
