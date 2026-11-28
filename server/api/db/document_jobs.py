"""Page checkpoints and original/view bytes live in PostgreSQL, not Redis."""
from __future__ import annotations

import hashlib
import json
from pathlib import Path
import uuid

from psycopg.rows import dict_row
from psycopg.types.json import Jsonb

from db.pool import sync_pool


class DocumentPending(Exception):
    def __init__(self, job_id, state="queued"):
        self.job_id, self.state = str(job_id), state
        super().__init__(f"첨부 화면 분석 작업 {job_id}: {state}")


def analysis_identity(filename='document.pdf'):
    from extractors.image_analysis import IMAGE_ANALYSIS_VERSION
    from api.document_model import enabled
    if Path(filename).suffix.lower() in {'.doc','.docx','.ppt','.pptx','.xls','.xlsx'}:
        from office_engine import source_identity
        descriptor=['office_objects',source_identity(),IMAGE_ANALYSIS_VERSION]
    else:
        from extractors.pdf_document import VERSION
        from parsers.pdf_engine import identity
        from parsers.pdf_structure import VERSION as STRUCTURE_VERSION
        descriptor=['pdf_pages',VERSION,STRUCTURE_VERSION,identity()]
    return hashlib.sha256(json.dumps([descriptor,{'ocr_enabled':enabled()}],sort_keys=True).encode()).hexdigest()


def resolve_or_queue(data, filename, source_url, notice_url, assets_root):
    from db.assets import MAX_ASSET_BYTES
    if len(data) >= MAX_ASSET_BYTES:
        raise ValueError("DB 첨부파일은 파일당 1GB 미만이어야 합니다.")
    digest, policy = hashlib.sha256(data).hexdigest(), analysis_identity(filename)
    identity = hashlib.sha256(json.dumps([notice_url, filename, source_url, digest, policy]).encode()).hexdigest()
    suffix = Path(filename).suffix.lower()
    phase, total = "render", None
    if suffix == ".pdf":
        import pymupdf
        with pymupdf.open(stream=data, filetype="pdf") as pdf:
            total = len(pdf)
        phase = "pages"
    with sync_pool.connection() as conn:
        with conn.cursor(row_factory=dict_row) as cursor:
            cursor.execute("""INSERT INTO document_analysis_job
                (job_id,identity,notice_url,filename,source_url,source_sha256,source_data,analysis_identity,phase,unit_count)
                VALUES (%s,%s,%s,%s,%s,%s,%s,%s,%s,%s) ON CONFLICT (identity) DO NOTHING""",
                (uuid.uuid4(), identity, notice_url, filename, source_url, digest, data, policy, phase, total))
            cursor.execute("SELECT * FROM document_analysis_job WHERE identity=%s", (identity,))
            job = cursor.fetchone()
    if job["state"] == "complete":
        return materialize(job, assets_root)
    raise DocumentPending(job["job_id"], job["state"])


def load(job_id):
    with sync_pool.connection() as conn:
        with conn.cursor(row_factory=dict_row) as cursor:
            cursor.execute("SELECT * FROM document_analysis_job WHERE job_id=%s", (job_id,))
            value = cursor.fetchone()
    if not value:
        raise ValueError("첨부 분석 작업이 없습니다.")
    return value


def claim(job_id):
    token = uuid.uuid4()
    with sync_pool.connection() as conn:
        # Serialize rendering/inference jobs across workers, not just threads.
        conn.execute("SELECT pg_advisory_xact_lock(71120422)")
        conn.execute("""UPDATE document_analysis_job SET state='queued', lease_token=NULL, lease_until=NULL
                        WHERE state='processing' AND lease_until < now()""")
        row = conn.execute("""UPDATE document_analysis_job SET state='processing',lease_token=%s,
                      lease_until=now()+interval '40 minutes',updated_at=now()
                      WHERE job_id=%s AND state='queued'
                        AND NOT EXISTS (SELECT 1 FROM document_analysis_job WHERE lease_token IS NOT NULL AND lease_until>now())
                      RETURNING job_id""", (token, job_id)).fetchone()
    return str(token) if row else None


def _owned(conn, job_id, token):
    row = conn.execute("SELECT state FROM document_analysis_job WHERE job_id=%s AND lease_token=%s AND lease_until>now() FOR UPDATE", (job_id, token)).fetchone()
    if not row or row[0] not in {"processing", "paused"}:
        raise RuntimeError("첨부 분석 작업의 실행권이 만료됐습니다.")
    return row[0]


def save_view(job_id, token, rendered):
    from db.assets import MAX_ASSET_BYTES
    if Path(rendered["storage_path"]).stat().st_size >= MAX_ASSET_BYTES:
        raise ValueError("변환 PDF는 파일당 1GB 미만이어야 합니다.")
    data = Path(rendered["storage_path"]).read_bytes()
    if hashlib.sha256(data).hexdigest() != rendered["view_sha256"]:
        raise ValueError("변환 화면 무결성 검증 실패")
    with sync_pool.connection() as conn:
        state = _owned(conn, job_id, token)
        conn.execute("""UPDATE document_analysis_job SET view_data=%s,render_info=%s,unit_count=%s,
            phase='pages',state=%s,lease_token=NULL,lease_until=NULL,failure_attempts=0,last_error=NULL,updated_at=now()
            WHERE job_id=%s""", (data, Jsonb({k:v for k,v in rendered.items() if k != "storage_path"}), rendered["unit_count"], "paused" if state == "paused" else "queued", job_id))


def save_page(job_id, token, number, result, elapsed):
    with sync_pool.connection() as conn:
        state = _owned(conn, job_id, token)
        row = conn.execute("SELECT next_unit,unit_count FROM document_analysis_job WHERE job_id=%s", (job_id,)).fetchone()
        if number != row[0] or number > row[1]:
            raise ValueError("페이지 체크포인트 순서가 일치하지 않습니다.")
        conn.execute("INSERT INTO document_analysis_page(job_id,unit_number,result,elapsed_seconds) VALUES (%s,%s,%s,%s)", (job_id, number, Jsonb(result), elapsed))
        conn.execute("""UPDATE document_analysis_job SET next_unit=next_unit+1,figure_count=figure_count+%s,
            phase=CASE WHEN next_unit=unit_count THEN 'assemble' ELSE 'pages' END,
            state=%s,lease_token=NULL,lease_until=NULL,failure_attempts=0,last_error=NULL,updated_at=now()
            WHERE job_id=%s""", (result.get("figure_count", 0), "paused" if state == "paused" else "queued", job_id))


def pages(job_id):
    with sync_pool.connection() as conn:
        return [row[0] for row in conn.execute("SELECT result FROM document_analysis_page WHERE job_id=%s ORDER BY unit_number", (job_id,))]


def finish(job_id, token, result):
    with sync_pool.connection() as conn:
        _owned(conn, job_id, token)
        row = conn.execute("SELECT unit_count,(SELECT count(*) FROM document_analysis_page p WHERE p.job_id=j.job_id) FROM document_analysis_job j WHERE job_id=%s", (job_id,)).fetchone()
        if not row or row[0] != row[1]:
            raise ValueError("미완료 페이지가 있어 문서를 저장할 수 없습니다.")
        # Page checkpoints remain separate; do not duplicate their JSON in a
        # second document-sized array on each write.
        conn.execute("""UPDATE document_analysis_job SET result=%s,state='complete',phase='complete',
            lease_token=NULL,lease_until=NULL,last_error=NULL,updated_at=now() WHERE job_id=%s""",
            (Jsonb({k:v for k,v in result.items() if k != "pages"}), job_id))


def finish_native(job_id, token, result):
    """Office has native objects, not a queue of pages to retranscribe."""
    from db.assets import MAX_ASSET_BYTES
    view=next(a for a in result['derived_assets'] if a['kind']=='attachment_rendered_pdf')
    if Path(view['storage_path']).stat().st_size>=MAX_ASSET_BYTES:
        raise ValueError('Office 미리보기는 파일당 1GB 미만이어야 합니다.')
    data=Path(view['storage_path']).read_bytes()
    digest=hashlib.sha256(data).hexdigest()
    if digest!=view['sha256']:
        raise ValueError('Office 미리보기 무결성 검증 실패')
    result={**result,'analysis_kind':'office_objects'}
    info={**result['document'].get('rendering_metrics',{}),'view_sha256':digest,'renderer':result['engine']}
    with sync_pool.connection() as conn:
        _owned(conn,job_id,token)
        conn.execute("""UPDATE document_analysis_job SET result=%s,view_data=%s,render_info=%s,
            unit_count=1,next_unit=2,figure_count=%s,state='complete',phase='complete',
            lease_token=NULL,lease_until=NULL,last_error=NULL,updated_at=now() WHERE job_id=%s""",
            (Jsonb(result),data,Jsonb(info),len(result.get('figures',[])),job_id))


def fail(job_id, token, error, *, retryable=True):
    with sync_pool.connection() as conn:
        if not conn.execute("SELECT 1 FROM document_analysis_job WHERE job_id=%s AND lease_token=%s", (job_id, token)).fetchone():
            return
        conn.execute("""UPDATE document_analysis_job SET failure_attempts=failure_attempts+1,
            state=CASE WHEN state='paused' THEN 'paused' WHEN %s OR failure_attempts>=2 THEN 'failed' ELSE 'queued' END,
            last_error=%s,lease_token=NULL,lease_until=NULL,updated_at=now() WHERE job_id=%s""", (not retryable, str(error)[:2000], job_id))


def control(job_id, action):
    with sync_pool.connection() as conn:
        if action == "pause":
            conn.execute("UPDATE document_analysis_job SET state='paused',updated_at=now() WHERE job_id=%s AND state IN ('queued','processing')", (job_id,))
        elif action == "resume":
            conn.execute("""UPDATE document_analysis_job SET state=CASE WHEN lease_token IS NOT NULL AND lease_until>now() THEN 'processing' ELSE 'queued' END,
                failure_attempts=0,last_error=NULL,updated_at=now() WHERE job_id=%s AND state IN ('paused','failed')""", (job_id,))
        else:
            raise ValueError("지원하지 않는 작업 제어입니다.")


def pending_ids():
    with sync_pool.connection() as conn:
        conn.execute("""UPDATE document_analysis_job SET state='queued',lease_token=NULL,lease_until=NULL
            WHERE state='processing' AND lease_until<now()""")
        return [str(row[0]) for row in conn.execute("SELECT job_id FROM document_analysis_job WHERE state='queued' ORDER BY updated_at LIMIT 8")]


def unfinished_count():
    with sync_pool.connection() as conn:
        return conn.execute("SELECT count(*) FROM document_analysis_job WHERE state <> 'complete'").fetchone()[0]


def ready_notices():
    with sync_pool.connection() as conn:
        return [(r[0], r[1]) for r in conn.execute("""WITH latest AS (
            SELECT DISTINCT ON (notice_url,filename,source_url) * FROM document_analysis_job
            ORDER BY notice_url,filename,source_url,created_at DESC)
            SELECT DISTINCT s.code,c.url
            FROM latest j JOIN crawl_url_state c ON c.url=j.notice_url JOIN source s USING(source_id)
            WHERE j.state='complete' AND c.status IN ('collecting','failed')
              AND NOT EXISTS (SELECT 1 FROM latest other WHERE other.notice_url=j.notice_url AND other.state<>'complete')
            LIMIT 8""")]


def list_jobs():
    with sync_pool.connection() as conn:
        with conn.cursor(row_factory=dict_row) as cursor:
            cursor.execute("""SELECT job_id,notice_url,filename,state,phase,unit_count,next_unit-1 AS completed_units,
                failure_attempts,last_error,render_info,created_at,updated_at FROM document_analysis_job
                ORDER BY updated_at DESC LIMIT 100""")
            return [dict(row) for row in cursor]


def stage_view(job, assets_root):
    folder = Path(assets_root) / "document-jobs" / str(job["job_id"])
    folder.mkdir(parents=True, exist_ok=True)
    raw = bytes(job["view_data"] if job["view_data"] is not None else job["source_data"])
    expected = (job.get("render_info") or {}).get("view_sha256") or job["source_sha256"]
    if hashlib.sha256(raw).hexdigest() != expected:
        raise ValueError("DB 페이지 화면 무결성 검증 실패")
    view = folder / "view.pdf"
    view.write_bytes(raw)
    return view


def materialize(job, assets_root):
    """Restore selected figure assets and historical crops from saved placements."""
    import copy
    import io
    import pymupdf
    from PIL import Image
    from extractors.page_assets import root as _root
    result = copy.deepcopy(job["result"])
    if result.get('analysis_kind')=='office_objects':
        from extractors.office import read_office
        restored=read_office(bytes(job['source_data']),job['filename'],Path(assets_root))
        if restored['text']!=result['text']:
            raise ValueError('Office 원본 구조와 저장된 전사 결과가 일치하지 않습니다.')
        return {**restored,'analysis_kind':'office_objects','job_id':str(job['job_id'])}
    view = stage_view(job, assets_root)
    root = _root(assets_root, job["source_sha256"])
    # The stored result's paths are hints only. DB-only restore must work even
    # after every original working directory has disappeared.
    with pymupdf.open(view) as pdf:
        mapping = {}
        rendered = {}
        for figure in result.get("figures", []):
            number = figure.get("slideNumber") or figure.get("pageNumber")
            page = pdf[number - 1]
            if number not in rendered:
                # Only one active page canvas. A long document must not keep
                # hundreds of decoded pages in RAM while restoring its crops.
                rendered.clear()
                scale = min(2, 2000 / max(page.rect.width, page.rect.height))
                pixels = page.get_pixmap(matrix=pymupdf.Matrix(scale, scale), alpha=False).tobytes("png")
                with Image.open(io.BytesIO(pixels)) as opened:
                    image = opened.convert("RGB")
                image.save(root / f"source-{number:05d}.png", "PNG")
                image.thumbnail((2000, 2000), Image.Resampling.LANCZOS)
                rendered[number] = image
            image = rendered[number]
            if figure.get("bboxPixels"):
                if list(image.size) != figure.get("bboxCoordinateSize"):
                    raise ValueError("저장된 그림 좌표의 화면 크기와 재생성한 화면 크기가 다릅니다.")
                image = image.crop(tuple(figure["bboxPixels"]))
            filename = Path(figure.get("filename") or f"source-{number:05d}.png").name
            path = root / filename
            image.save(path, "PNG")
            sha = hashlib.sha256(path.read_bytes()).hexdigest()
            if figure.get("bboxPixels") and sha != figure["sha256"]:
                raise ValueError("개별 그림 재생성 무결성 검증 실패")
            mapping[(number, figure["number"])] = str(path)
            figure["storagePath"] = str(path)
            figure["sha256"] = sha
        for asset in result.get("derived_assets", []):
            if asset["kind"] == "attachment_rendered_pdf":
                asset["storage_path"] = str(view)
            elif asset.get("figure"):
                figure = asset["figure"]
                number = figure.get("slideNumber") or figure.get("pageNumber")
                path = mapping[(number, figure["number"])]
                figure["storagePath"] = asset["storage_path"] = path
                asset["sha256"] = figure["sha256"] = hashlib.sha256(Path(path).read_bytes()).hexdigest()
        for content in result.get("figure_contents", []):
            figure = content.get("figure")
            if figure:
                number = figure.get("slideNumber") or figure.get("pageNumber")
                figure["storagePath"] = mapping[(number, figure["number"])]
    result["job_id"] = str(job["job_id"])
    return result


def resume_notice(notice_url):
    """An explicit retry resumes only this notice's latest failed/paused attachment jobs."""
    with sync_pool.connection() as conn:
        conn.execute("""WITH latest AS (
            SELECT DISTINCT ON (filename,source_url) job_id FROM document_analysis_job
            WHERE notice_url=%s ORDER BY filename,source_url,created_at DESC)
            UPDATE document_analysis_job SET state=CASE WHEN lease_token IS NOT NULL AND lease_until>now()
                THEN 'processing' ELSE 'queued' END, failure_attempts=0,last_error=NULL,updated_at=now()
            WHERE job_id IN (SELECT job_id FROM latest) AND state IN ('paused','failed')""", (notice_url,))
