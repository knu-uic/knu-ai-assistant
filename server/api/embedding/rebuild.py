"""Blue-green builds for persistent, model-specific embedding datasets."""
from __future__ import annotations

import json

from threading import Lock, Thread

from db.pool import sync_pool
from embedding.datasets import (
    activate_dataset,
    active_dataset_id,
    ensure_dataset,
    ensure_search_index,
    find_dataset,
    get_dataset,
)
from embedding.embed import prepare_document_chunks
from model import get_embeddings


_lock = Lock()
_status: dict = {
    "state": "idle", "completed": 0, "total": 0,
    "target": None, "dataset_id": None,
}
_ADVISORY_LOCK_NAMESPACE = 126348


def rebuild_status() -> dict:
    with _lock:
        return dict(_status)


def _set_status(**values) -> None:
    with _lock:
        _status.update(values)


def _set_dataset(dataset_id: int, **values) -> None:
    allowed = {
        "status", "completed_notices", "total_notices", "total_chunks", "error"
    }
    values = {key: value for key, value in values.items() if key in allowed}
    if not values:
        return
    assignments = [f"{key}=%s" for key in values]
    with sync_pool.connection() as conn:
        conn.execute(
            f"UPDATE embedding_dataset SET {', '.join(assignments)}, updated_at=now() WHERE embedding_dataset_id=%s",
            (*values.values(), dataset_id),
        )
        conn.commit()


def start_rebuild(target: dict, *, force: bool = False) -> dict:
    with _lock:
        if _status["state"] == "running":
            raise RuntimeError("이미 임베딩 데이터셋 생성이 진행 중입니다.")

    existing = find_dataset(target)
    if (
        existing
        and existing["status"] == "ready"
        and existing["completed_at"] is not None
        and not force
    ):
        activate_dataset(existing["id"], api_key=target.get("api_key", ""))
        _set_status(
            state="complete", completed=existing["completed_notices"],
            total=existing["total_notices"], dataset_id=existing["id"],
            target={key: target[key] for key in ("provider", "model", "dimension")},
            reused=True, error=None,
        )
        return rebuild_status()

    dataset_id = existing["id"] if existing else ensure_dataset(target, status="stale")
    if dataset_id == active_dataset_id():
        raise RuntimeError("현재 사용 중인 데이터셋은 다시 생성할 수 없습니다.")
    _set_dataset(dataset_id, status="building", completed_notices=0, error=None)
    _set_status(
        state="running", completed=0, total=0, dataset_id=dataset_id,
        target={key: target[key] for key in ("provider", "model", "dimension")},
        reused=False, error=None,
    )
    Thread(target=_run_rebuild, args=(dict(target), dataset_id), daemon=True).start()
    return rebuild_status()


def resume_dataset(dataset_id: int, *, api_key: str = "") -> dict:
    dataset = get_dataset(dataset_id)
    if not dataset:
        raise RuntimeError("임베딩 데이터셋을 찾을 수 없습니다.")
    return start_rebuild(
        {
            "provider": dataset["provider"], "model": dataset["model"],
            "dimension": dataset["dimension"], "base_url": dataset["base_url"],
            "chunk_size": dataset["chunk_size"],
            "chunk_overlap": dataset["chunk_overlap"],
            "api_key": api_key,
        },
        force=True,
    )


def recover_interrupted_builds() -> None:
    if rebuild_status()["state"] == "running":
        return
    with sync_pool.connection() as conn:
        dataset_ids = [
            int(row[0]) for row in conn.execute(
                "SELECT embedding_dataset_id FROM embedding_dataset WHERE status='building'"
            ).fetchall()
        ]
    for dataset_id in dataset_ids:
        with sync_pool.connection() as conn:
            acquired = conn.execute(
                "SELECT pg_try_advisory_lock(%s, %s)",
                (_ADVISORY_LOCK_NAMESPACE, dataset_id),
            ).fetchone()[0]
            if not acquired:
                continue
            try:
                conn.execute(
                    """
                    UPDATE embedding_dataset
                    SET status='failed',
                        error='서버가 재시작되어 작업이 중단되었습니다. 동기화를 눌러 이어서 생성하세요.',
                        updated_at=now()
                    WHERE embedding_dataset_id=%s AND status='building'
                    """,
                    (dataset_id,),
                )
                conn.commit()
            finally:
                conn.execute(
                    "SELECT pg_advisory_unlock(%s, %s)",
                    (_ADVISORY_LOCK_NAMESPACE, dataset_id),
                )


def sync_stale_datasets() -> None:
    """Refresh retained local datasets after a crawl without activating them."""
    if rebuild_status()["state"] == "running":
        return
    with sync_pool.connection() as conn:
        rows = conn.execute(
            """
            SELECT embedding_dataset_id, provider, model, dimension, base_url, chunk_size, chunk_overlap
            FROM embedding_dataset
            WHERE status='stale'
            ORDER BY embedding_dataset_id
            """
        ).fetchall()
    active = active_dataset_id()
    for row in rows:
        dataset_id = int(row[0])
        if dataset_id == active:
            continue
        target = {
            "provider": row[1], "model": row[2], "dimension": row[3],
            "base_url": row[4], "chunk_size": row[5],
            "chunk_overlap": row[6], "api_key": "",
        }
        _set_status(
            state="running", completed=0, total=0, dataset_id=dataset_id,
            target={key: target[key] for key in ("provider", "model", "dimension")},
            reused=False, error=None,
        )
        _run_rebuild(target, dataset_id, activate_when_ready=False)


def _run_rebuild(
    target: dict,
    dataset_id: int | None = None,
    *,
    activate_when_ready: bool = True,
) -> None:
    dataset_id = dataset_id or ensure_dataset(target, status="building")
    with sync_pool.connection() as lock_conn:
        acquired = lock_conn.execute(
            "SELECT pg_try_advisory_lock(%s, %s)",
            (_ADVISORY_LOCK_NAMESPACE, dataset_id),
        ).fetchone()[0]
        if not acquired:
            _set_status(
                state="failed", dataset_id=dataset_id,
                error="다른 프로세스에서 이 데이터셋을 생성 중입니다.",
            )
            return
        try:
            _run_rebuild_body(
                target, dataset_id, activate_when_ready=activate_when_ready
            )
        finally:
            lock_conn.execute(
                "SELECT pg_advisory_unlock(%s, %s)",
                (_ADVISORY_LOCK_NAMESPACE, dataset_id),
            )


def _run_rebuild_body(
    target: dict,
    dataset_id: int,
    *,
    activate_when_ready: bool,
) -> None:
    try:
        with sync_pool.connection() as conn:
            notices = conn.execute(
                """
                SELECT content_id, title, COALESCE(body_content, content, '')
                FROM content
                WHERE COALESCE(extra->>'retrieval_mode', '') <> 'curriculum_sql'
                  AND NOT COALESCE(extra ? 'curriculum', false)
                ORDER BY content_id
                """
            ).fetchall()
        _set_status(total=len(notices), dataset_id=dataset_id)
        _set_dataset(
            dataset_id, status="building", total_notices=len(notices),
            completed_notices=0, error=None,
        )
        embedder = get_embeddings(target) if notices else None

        for completed, (notice_id, title, body_content) in enumerate(notices, start=1):
            with sync_pool.connection() as conn:
                asset_rows = conn.execute(
                    """
                    SELECT a.kind, a.filename, a.extracted_text, a.extra, a.asset_id, b.sha256, a.source_url
                    FROM content_asset a LEFT JOIN content_asset_blob b USING(asset_id)
                    WHERE content_id=%s AND COALESCE(extracted_text, '') <> ''
                    ORDER BY order_idx, asset_id
                    """,
                    (notice_id,),
                ).fetchall()
            attachment_contents = _stored_attachment_contents(asset_rows)
            chunks = prepare_document_chunks(
                title,
                body_content,
                attachment_contents,
                chunk_size=int(target.get("chunk_size", 280)),
                chunk_overlap=int(target.get("chunk_overlap", 80)),
                include_provenance=True,
            )
            from db.documents import bind_chunk_source
            assets = [(row[4], row[0], row[1], row[3], row[6], row[5])
                      for row in asset_rows if len(row) > 6]
            chunks = [(*row[:4], bind_chunk_source(row[4], assets)[0]) for row in chunks]
            from embedding.search_inputs import embed_prepared
            from model import local_inference_slot
            with local_inference_slot(target['provider']):
                indexed = embed_prepared(chunks, embedder, dimension=int(target['dimension']))
            with sync_pool.connection() as conn:
                current = conn.execute("SELECT title,COALESCE(body_content,content,'') FROM content WHERE content_id=%s FOR UPDATE", (notice_id,)).fetchone()
                current_assets = conn.execute("""SELECT a.kind,a.filename,a.extracted_text,a.extra,a.asset_id,b.sha256,a.source_url
                    FROM content_asset a LEFT JOIN content_asset_blob b USING(asset_id)
                    WHERE content_id=%s AND COALESCE(extracted_text,'')<>'' ORDER BY order_idx,asset_id""", (notice_id,)).fetchall()
                if current != (title, body_content) or current_assets != asset_rows:
                    raise RuntimeError('임베딩 준비 중 문서가 수정됐습니다. 데이터셋을 다시 생성하세요.')
                conn.execute(
                    "DELETE FROM content_chunk WHERE content_id=%s AND embedding_dataset_id=%s",
                    (notice_id, dataset_id),
                )
                for row in indexed:
                    vector = row[2]
                    provenance = dict(row[5])
                    segments = provenance.pop('_search_segments', [])
                    parent = conn.execute(
                        """
                        INSERT INTO content_chunk
                            (content_id, chunk_idx, content, chunk_type,
                             attachment_name, embedding, embedding_provider,
                             embedding_model, embedding_dimension, embedding_dataset_id, source_asset_id, provenance)
                        VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s) RETURNING chunk_id
                        """,
                        (
                            notice_id, row[0], row[1], row[3], row[4], vector,
                            target["provider"], target["model"], target["dimension"],
                            dataset_id,
                            provenance.get("asset_id"),
                            json.dumps(provenance, ensure_ascii=False),
                        ),
                    ).fetchone()[0]
                    from db.documents import insert_search_segments
                    insert_search_segments(conn, parent, dataset_id, segments)
                conn.execute(
                    """
                    UPDATE embedding_dataset
                    SET completed_notices=%s,
                        total_chunks=(SELECT count(*) FROM content_chunk WHERE embedding_dataset_id=%s),
                        updated_at=now()
                    WHERE embedding_dataset_id=%s
                    """,
                    (completed, dataset_id, dataset_id),
                )
                conn.commit()
            _set_status(completed=completed)

        with sync_pool.connection() as conn:
            total_chunks = conn.execute(
                "SELECT count(*) FROM content_chunk WHERE embedding_dataset_id=%s", (dataset_id,)
            ).fetchone()[0]
            failures = conn.execute(
                "SELECT count(*) FROM content_chunk_search WHERE embedding_dataset_id=%s AND error IS NOT NULL", (dataset_id,)
            ).fetchone()[0]
            failure_message = f"검색 입력 {failures}개 임베딩 실패. 원문과 성공 벡터는 보존되었으며 기존 데이터셋을 유지합니다." if failures else None
            conn.execute(
                """UPDATE embedding_dataset
                SET status=%s, completed_notices=%s, total_notices=%s,
                    total_chunks=%s, error=%s, completed_at=now(),
                    last_synced_at=now(), updated_at=now()
                WHERE embedding_dataset_id=%s""",
                ('failed' if failures else 'ready', len(notices), len(notices), total_chunks, failure_message, dataset_id),
            )
            conn.commit()
        if failures:
            raise RuntimeError(failure_message)
        ensure_search_index(dataset_id, int(target["dimension"]))
        if activate_when_ready:
            activate_dataset(dataset_id, api_key=target.get("api_key", ""))
        _set_status(
            state="complete", completed=len(notices), total=len(notices),
            dataset_id=dataset_id,
        )
    except Exception as exc:
        if dataset_id is not None:
            _set_dataset(dataset_id, status="failed", error=str(exc))
        _set_status(state="failed", error=str(exc), dataset_id=dataset_id)


def _stored_attachment_contents(rows: list[tuple]) -> list[dict]:
    """Recreate the searchable attachment inputs persisted during crawling."""
    audit_kinds = {
        "attachment_hwp_structure", "attachment_hwp_markdown",
        "attachment_hwp_validation", "attachment_hwp_binary",
        "attachment_page_view",
    }
    figure_kinds = {"attachment_hwp_image", "attachment_document_image"}
    result: list[dict] = []
    documents = {row[1]: (row[3] or {}).get("document") for row in rows if isinstance(row[3], dict) and (row[3] or {}).get("document")}
    for row in rows:
        kind, filename, extracted_text, extra = row[:4]
        text = str(extracted_text or "").strip()
        if not text or kind in audit_kinds:
            continue
        metadata = extra if isinstance(extra, dict) else {}
        if kind in figure_kinds and documents.get(metadata.get("parentAttachment")):
            marker = (metadata.get("figure") or {}).get("marker")
            if marker and any(b.get("figure_marker") == marker for b in documents[metadata["parentAttachment"]].get("blocks", [])):
                continue
        if kind == "inline_image":
            result.append({
                "name": f"__body__ · {filename or '본문 그림'}",
                "text": text,
                "type": "body_figure",
            })
        elif kind in figure_kinds:
            parent = str(metadata.get("parentAttachment") or filename or "첨부 그림")
            result.append({
                "name": f"{parent} · {filename or '그림'}",
                "text": text,
                "type": "attachment_figure",
            })
        else:
            document = metadata.get("document")
            if len(row) > 4:
                from extractors.source_document import build_document
                document = dict(document or build_document(text, filename=filename or ""))
                document.update(asset_id=row[4], sha256=str(row[5]) if row[5] else document.get("sha256"), filename=filename)
            result.append({
                "name": filename or "첨부파일",
                "text": text,
                "type": kind or "attachment",
                **({"document": document} if document else {}),
            })
    return result
