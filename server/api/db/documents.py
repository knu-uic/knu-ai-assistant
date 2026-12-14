from __future__ import annotations

import hashlib
import json
from collections.abc import Collection
from datetime import date
from pathlib import Path
from typing import Any, NamedTuple
from urllib.parse import urlsplit

from api.runtime_settings import load_settings
from db.pool import sync_pool
from db.schema import _months_ago
from notice_deadlines import NOTICE_PERIOD_JOIN_SQL, notice_status_condition, notice_today
from notice_metadata import department_match_names


NOTICE_CATEGORIES = ("장학", "수강", "취업(진로)", "행사(공모전)", "일반(기타)")
CURRENT_NOTICE_EXTRACTION_VERSION = "notice-v47"
NOTICE_PERIOD_KINDS = (
    "application",
    "document_submission",
    "result_announcement",
    "event",
    "registration",
    "payment",
    "other",
)
NOTICE_AUDIENCE_KINDS = (
    "department",
    "grade",
    "enrollment_status",
    "student_level",
    "eligibility",
)


def _plain(value: Any) -> dict:
    if value is None:
        return {}
    if hasattr(value, "model_dump"):
        return value.model_dump()
    return dict(value)


def _clean_date(value):
    if value is None or not str(value).strip():
        return None
    return value


def _archive_notice_history(conn, protected_urls=(), *, registered_urls=None) -> int:
    scope = ""
    params = [list(protected_urls), _months_ago(notice_today(), 6)]
    if registered_urls is not None:
        scope = """
              AND url = ANY(%s)
              AND EXISTS (SELECT 1 FROM crawl_url_state c
                          WHERE c.url = content.url AND c.source_id = content.source_id)
        """
        params.append(list(registered_urls))
    return conn.execute(
        f"""
            UPDATE content
            SET archived_at = now(), archive_reason = 'notice_history', updated_at = now()
            WHERE content_type = 'notice'
              AND archived_at IS NULL
              AND NOT is_pinned
              AND NOT (url = ANY(%s))
              AND COALESCE(posted_at, (crawled_at AT TIME ZONE 'Asia/Seoul')::date) < %s
              {scope}
        """,
        params,
    ).rowcount


def archive_documents(protected_urls: set[str] | None = None) -> int:
    """Move notices to history after six months."""
    protected = protected_urls or set()
    with sync_pool.connection() as conn:
        archived = _archive_notice_history(conn, protected)
        conn.commit()

    print(f"🗄️ 과거 공지 분류 완료: {archived}건 (보호 URL {len(protected)}건)")
    return archived


def _reconcile_registered_notice_history(conn, urls: Collection[str]) -> None:
    conn.execute(
        """
        UPDATE content n
        SET is_pinned = c.is_pinned,
            posted_at = COALESCE(n.posted_at, c.posted_at),
            archived_at = CASE WHEN c.is_pinned AND n.archive_reason = 'notice_history'
                              THEN NULL ELSE n.archived_at END,
            archive_reason = CASE WHEN c.is_pinned THEN NULLIF(n.archive_reason, 'notice_history')
                                 ELSE n.archive_reason END,
            updated_at = now()
        FROM crawl_url_state c
        WHERE n.url = c.url AND n.source_id = c.source_id
          AND n.content_type = 'notice' AND n.url = ANY(%s)
          AND (n.is_pinned IS DISTINCT FROM c.is_pinned
               OR (n.posted_at IS NULL AND c.posted_at IS NOT NULL)
               OR (c.is_pinned AND n.archive_reason = 'notice_history'))
        """,
        (list(urls),),
    )
    _archive_notice_history(conn, registered_urls=urls)


def reconcile_registered_notice_history(urls: Collection[str]) -> None:
    """Refresh the selected notices using their registered board metadata."""
    if urls:
        with sync_pool.connection() as conn:
            _reconcile_registered_notice_history(conn, urls)
            conn.commit()


def sync_pinned_urls(pinned_urls: set[str]) -> None:
    with sync_pool.connection() as conn:
        conn.execute("UPDATE content SET is_pinned = false WHERE is_pinned = true")
        if pinned_urls:
            conn.execute(
                """UPDATE content SET is_pinned = true,
                    archived_at = CASE WHEN archive_reason = 'notice_history' THEN NULL ELSE archived_at END,
                    archive_reason = NULLIF(archive_reason, 'notice_history')
                    WHERE url = ANY(%s)""",
                (list(pinned_urls),),
            )
        conn.commit()
    print(f"📌 고정 공지 동기화 완료: 현재 고정 URL {len(pinned_urls)}건")


def upsert_source(
    code: str,
    name: str,
    kind: str,
    department: str | None,
    base_url: str | None,
) -> int:
    with sync_pool.connection() as conn:
        row = conn.execute(
            """
            INSERT INTO source (code, name, kind, department, base_url)
            VALUES (%s, %s, %s, %s, %s)
            ON CONFLICT (code) DO UPDATE SET
                name = EXCLUDED.name,
                kind = EXCLUDED.kind,
                department = EXCLUDED.department,
                base_url = EXCLUDED.base_url
            RETURNING source_id
            """,
            (code, name, kind, department, base_url),
        ).fetchone()
        assert row is not None
        conn.commit()
        return row[0]


def document_exists(url: str) -> bool:
    with sync_pool.connection() as conn:
        row = conn.execute(
            "SELECT EXISTS(SELECT 1 FROM content WHERE url = %s)",
            (url,),
        ).fetchone()
        return bool(row and row[0])


def document_is_current(url: str) -> bool:
    """현재 파서 버전으로 재수집된 공지인지 확인한다.

    URL만 존재한다고 건너뛰면 본문·첨부 파서를 개선해도 기존 오염
    데이터가 영원히 남는다. 버전이 다른 문서는 다음 수집에서 한 번 재처리한다.
    """
    with sync_pool.connection() as conn:
        row = conn.execute(
            "SELECT extraction_version FROM content WHERE url = %s",
            (url,),
        ).fetchone()
        return bool(row and row[0] == CURRENT_NOTICE_EXTRACTION_VERSION)


def register_crawl_records(source_id: int, records: list[dict]) -> dict[str, int]:
    """목록 동기화 결과를 상세 수집 시작 없이 등록한다.

    기존 행의 상태·단계·체크포인트·재시도 이력은 그대로 보존한다.
    """
    if not records:
        return {"registered": 0, "new": 0}

    from datetime import datetime

    def parse_date(raw):
        value = str(raw or "").strip().replace(".", "-").replace("/", "-").rstrip("-")
        try:
            return datetime.strptime(value[:10], "%Y-%m-%d").date()
        except ValueError:
            return None

    unique: dict[str, dict] = {record["url"]: record for record in records}
    urls = list(unique)
    posted_dates = [parse_date(unique[url].get("posted_at")) for url in urls]
    pinned = [bool(unique[url].get("is_pinned")) for url in urls]
    titles = [str(unique[url].get("title") or "제목 확인 중") for url in urls]

    with sync_pool.connection() as conn:
        existing = conn.execute(
            "SELECT count(*) FROM crawl_url_state WHERE url = ANY(%s)",
            (urls,),
        ).fetchone()
        conn.execute(
            """
            INSERT INTO crawl_url_state
                (url, source_id, status, posted_at, is_pinned, title, stage)
            SELECT value.url, %s, 'discovered', value.posted_at, value.is_pinned,
                   value.title, '목록 등록'
            FROM unnest(%s::varchar[], %s::date[], %s::boolean[], %s::text[])
                 AS value(url, posted_at, is_pinned, title)
            ON CONFLICT (url) DO UPDATE SET
                source_id = EXCLUDED.source_id,
                posted_at = COALESCE(EXCLUDED.posted_at, crawl_url_state.posted_at),
                is_pinned = EXCLUDED.is_pinned,
                title = EXCLUDED.title,
                last_seen_at = now(),
                updated_at = now()
            """,
            (source_id, urls, posted_dates, pinned, titles),
        )
        conn.commit()
    existing_count = int(existing[0]) if existing else 0
    return {"registered": len(urls), "new": len(urls) - existing_count}


def select_crawl_records(
    source_id: int,
    records: list[dict],
    *,
    recent_days: int = 7,
) -> list[dict]:
    """URL 상태를 일괄 대조해 상세 처리가 필요한 기록만 반환한다."""
    if not records:
        return []

    from datetime import date, datetime

    def parse_date(raw) -> date | None:
        value = str(raw or "").strip().replace(".", "-").replace("/", "-").rstrip("-")
        try:
            return datetime.strptime(value[:10], "%Y-%m-%d").date()
        except ValueError:
            return None

    unique: dict[str, dict] = {record["url"]: record for record in records}
    urls = list(unique)
    posted_dates = [parse_date(unique[url].get("posted_at")) for url in urls]
    pinned = [bool(unique[url].get("is_pinned")) for url in urls]
    titles = [str(unique[url].get("title") or "제목 확인 중") for url in urls]

    with sync_pool.connection() as conn:
        conn.execute(
            """
            INSERT INTO crawl_url_state
                (url, source_id, status, posted_at, is_pinned, title, stage)
            SELECT value.url, %s, 'discovered', value.posted_at, value.is_pinned,
                   value.title, '목록 등록'
            FROM unnest(%s::varchar[], %s::date[], %s::boolean[], %s::text[])
                 AS value(url, posted_at, is_pinned, title)
            ON CONFLICT (url) DO UPDATE SET
                source_id = EXCLUDED.source_id,
                posted_at = COALESCE(EXCLUDED.posted_at, crawl_url_state.posted_at),
                is_pinned = EXCLUDED.is_pinned,
                title = EXCLUDED.title,
                last_seen_at = now(),
                updated_at = now()
            """,
            (source_id, urls, posted_dates, pinned, titles),
        )
        rows = conn.execute(
            """
            SELECT url, status
            FROM crawl_url_state
            WHERE url = ANY(%s)
            """,
            (urls,),
        ).fetchall()
        states = {row[0]: row[1] for row in rows}
        selected = [
            unique[url]
            for url in urls
            if states[url] in {"discovered", "collecting", "failed"}
        ]
        if selected:
            conn.execute(
                """
                UPDATE crawl_url_state
                SET status = 'collecting', stage = '본문·첨부 수집 중',
                    last_attempt_at = now(), attempt_count = attempt_count + 1,
                    updated_at = now()
                WHERE url = ANY(%s)
                """,
                ([record["url"] for record in selected],),
            )
        conn.commit()
    return selected


def save_crawl_checkpoint(source_id: int, item: dict) -> None:
    """Persist one fully collected notice so refinement can resume after a crash."""
    with sync_pool.connection() as conn:
        conn.execute(
            """
            UPDATE crawl_url_state
            SET source_id = %s,
                status = 'collected',
                title = %s,
                stage = 'LLM 정제 대기',
                checkpoint = %s,
                last_error = NULL,
                updated_at = now()
            WHERE url = %s
            """,
            (
                source_id,
                item.get("title") or "제목 확인 중",
                json.dumps(item, ensure_ascii=False, default=str),
                item["url"],
            ),
        )
        from db.assets import save_checkpoint_files
        save_checkpoint_files(conn,item["url"],item)
        conn.commit()


def load_crawl_checkpoints(source_id: int, urls: tuple[str, ...] | None = None) -> list[dict]:
    """Return collected/refining items that were not committed as final notices."""
    with sync_pool.connection() as conn:
        rows = conn.execute(
            """
            SELECT url, checkpoint
            FROM crawl_url_state
            WHERE source_id = %s
              AND (%s::text[] IS NULL OR url=ANY(%s))
              AND status IN ('collected', 'refining')
              AND checkpoint IS NOT NULL
            ORDER BY last_attempt_at NULLS LAST, url
            """,
            (source_id, list(urls) if urls is not None else None, list(urls) if urls is not None else None),
        ).fetchall()
        from db.assets import restore_checkpoint_files
        restored = [restore_checkpoint_files(conn,str(row[0]),dict(row[1])) for row in rows if isinstance(row[1],dict)]
    return restored


def save_crawl_attachment_checkpoint(
    url: str,
    attachment_name: str,
    value: dict,
) -> None:
    """Persist attachment-level progress/result while a detail page is running."""
    with sync_pool.connection() as conn:
        row = conn.execute(
            "SELECT checkpoint FROM crawl_url_state WHERE url = %s FOR UPDATE",
            (url,),
        ).fetchone()
        checkpoint = dict(row[0]) if row and isinstance(row[0], dict) else {}
        if checkpoint.get("kind") not in {None, "detail"}:
            checkpoint = {}
        checkpoint["kind"] = "detail"
        attachments = dict(checkpoint.get("attachments") or {})
        attachments[attachment_name] = value
        checkpoint["attachments"] = attachments
        from db.assets import save_checkpoint_files
        save_checkpoint_files(conn,url,value)
        conn.execute(
            """
            UPDATE crawl_url_state
            SET checkpoint = %s, updated_at = now()
            WHERE url = %s AND status IN ('collecting', 'failed')
            """,
            (json.dumps(checkpoint, ensure_ascii=False, default=str), url),
        )
        conn.commit()


def load_crawl_detail_checkpoints(source_id: int, urls: tuple[str, ...] | None = None) -> dict[str, dict]:
    """Return incomplete detail checkpoints, keyed by stable notice URL."""
    with sync_pool.connection() as conn:
        rows = conn.execute(
            """
            SELECT url, checkpoint
            FROM crawl_url_state
            WHERE source_id = %s
              AND (%s::text[] IS NULL OR url=ANY(%s))
              AND status IN ('collecting', 'failed')
              AND checkpoint IS NOT NULL
            """,
            (source_id, list(urls) if urls is not None else None, list(urls) if urls is not None else None),
        ).fetchall()
        from db.assets import restore_checkpoint_files
        result = {str(row[0]):restore_checkpoint_files(conn,str(row[0]),dict(row[1]))
                  for row in rows if isinstance(row[1],dict) and row[1].get("kind") == "detail"}
    return result


def mark_crawl_url_stage(url: str, status: str, stage: str) -> None:
    if status not in {"collecting", "collected", "refining"}:
        raise ValueError(f"Unsupported crawl checkpoint status: {status}")
    with sync_pool.connection() as conn:
        conn.execute(
            """
            UPDATE crawl_url_state
            SET status = %s, stage = %s, updated_at = now()
            WHERE url = %s
            """,
            (status, stage, url),
        )
        conn.commit()


def mark_crawl_url_completed(url: str, *, posted_at: date | None = None) -> None:
    with sync_pool.connection() as conn:
        conn.execute(
            """
            UPDATE crawl_url_state
            SET status = 'completed',
                posted_at = COALESCE(%s, posted_at),
                extraction_version = %s,
                completed_at = now(),
                last_error = NULL,
                stage = '완료',
                checkpoint = NULL,
                updated_at = now()
            WHERE url = %s
            """,
            (posted_at, CURRENT_NOTICE_EXTRACTION_VERSION, url),
        )
        conn.execute("DELETE FROM crawl_asset_blob WHERE url=%s",(url,))
        conn.execute("DELETE FROM document_analysis_job WHERE notice_url=%s AND state='complete'", (url,))
        conn.commit()


def mark_crawl_url_failed(url: str, error: str) -> None:
    with sync_pool.connection() as conn:
        conn.execute(
            """
            UPDATE crawl_url_state
            SET status = 'failed', stage = '실패', last_error = %s,
                last_attempt_at = now(), updated_at = now()
            WHERE url = %s
            """,
            (error[:4000], url),
        )
        conn.commit()


def upsert_extraction_review(source_id: int, item: dict) -> None:
    """품질 기준 미달 문서를 RAG 적재와 분리해 재검토 가능하게 보존한다."""
    qualities = item.get("extraction_quality") or []
    from db.assets import payload
    assets = item.get("assets") or []
    binaries = [payload(asset) for asset in assets]
    with sync_pool.connection() as conn:
        row = conn.execute(
            """
            INSERT INTO extraction_review
                (source_id, url, title, reason, quality, artifact_path)
            VALUES (%s, %s, %s, %s, %s, %s)
            ON CONFLICT (url) DO UPDATE SET
                source_id = EXCLUDED.source_id,
                title = EXCLUDED.title,
                reason = EXCLUDED.reason,
                quality = EXCLUDED.quality,
                artifact_path = EXCLUDED.artifact_path,
                updated_at = now() RETURNING id
            """,
            (
                source_id,
                item["url"],
                item.get("title") or "(제목 없음)",
                item.get("review_reason") or "extraction_quality_below_threshold",
                json.dumps(qualities, ensure_ascii=False),
                None,
            ),
        ).fetchone()
        review_id = row[0]
        conn.execute("DELETE FROM extraction_review_asset WHERE review_id=%s",(review_id,))
        for index,(asset,binary) in enumerate(zip(assets,binaries)):
            raw,digest = binary if binary is not None else (None,None)
            metadata = {key:value for key,value in asset.items() if key not in {"raw_bytes","storage_path"}}
            conn.execute("""INSERT INTO extraction_review_asset(review_id,order_idx,metadata,data,sha256,size_bytes)
                VALUES (%s,%s,%s,%s,%s,%s)""",(review_id,index,json.dumps(metadata,ensure_ascii=False,default=str),raw,digest,len(raw) if raw is not None else None))
        conn.commit()


def clear_extraction_review(url: str) -> None:
    with sync_pool.connection() as conn:
        conn.execute("DELETE FROM extraction_review WHERE url = %s", (url,))
        conn.commit()


def is_editorial_protected(url):
    with sync_pool.connection() as conn:
        return bool(conn.execute("SELECT 1 FROM content n JOIN content_editorial e USING(content_id) WHERE n.url=%s", (url,)).fetchone())


class DocumentDeleteBusy(ValueError):
    pass


def delete_stored_document(content_id: int) -> dict | None:
    """Delete one stored document, retaining its discoverable source URL."""
    with sync_pool.connection() as conn:
        result = _delete_stored_document(conn, content_id)
        conn.commit()
        return result


def _delete_stored_document(conn, content_id: int, *, preserve_shared=True) -> dict | None:
    from db.crawl_progress import forget_saved_notice_progress

    row = conn.execute('SELECT url,source_id,title,posted_at,is_pinned FROM content WHERE content_id=%s FOR UPDATE', (content_id,)).fetchone()
    if row is None:
        return None
    url = row[0]
    conn.execute("""INSERT INTO crawl_url_state(url,source_id,title,posted_at,is_pinned,status)
        VALUES(%s,%s,%s,%s,%s,'discovered') ON CONFLICT(url) DO NOTHING""", row)
    state = conn.execute('SELECT status FROM crawl_url_state WHERE url=%s FOR UPDATE', (url,)).fetchone()
    jobs = conn.execute('SELECT state FROM document_analysis_job WHERE notice_url=%s FOR UPDATE', (url,)).fetchall()
    if ((state and state[0] in {'collecting', 'refining'})
            or any(job[0] in {'queued', 'processing'} for job in jobs)
            or conn.execute("SELECT 1 FROM embedding_dataset WHERE status='building' LIMIT 1").fetchone()):
        raise DocumentDeleteBusy('수집·첨부 분석 또는 재임베딩 작업이 끝난 뒤 삭제하세요.')
    count = conn.execute('SELECT count(*) FROM content_chunk WHERE content_id=%s', (content_id,)).fetchone()[0]
    # Curriculum PDFs are shared originals even though legacy ingestion stores
    # them on the first intake document. Keep the original when deleting that
    # intake while sibling years remain. Blob/asset IDs stay unchanged.
    source = conn.execute('SELECT code FROM source WHERE source_id=%s', (row[1],)).fetchone()
    if preserve_shared and source and source[0].endswith('_curriculum'):
        sibling = conn.execute('SELECT content_id FROM content WHERE source_id=%s AND content_id<>%s ORDER BY content_id LIMIT 1 FOR UPDATE', (row[1], content_id)).fetchone()
        if sibling:
            conn.execute("UPDATE content_asset SET content_id=%s WHERE content_id=%s AND kind='attachment_pdf'", (sibling[0], content_id))
    assets = conn.execute('SELECT count(*) FROM content_asset WHERE content_id=%s', (content_id,)).fetchone()[0]
    datasets = [r[0] for r in conn.execute('SELECT DISTINCT embedding_dataset_id FROM content_chunk WHERE content_id=%s', (content_id,)).fetchall()]
    conn.execute('DELETE FROM document_analysis_job WHERE notice_url=%s', (url,))
    conn.execute('DELETE FROM extraction_review WHERE url=%s', (url,))
    # FK cascades remove assets/blobs, chunks/search vectors and editorial
    # drafts/publications. The checkpoint must not resurrect old content.
    conn.execute('DELETE FROM content WHERE content_id=%s', (content_id,))
    conn.execute("""UPDATE crawl_url_state SET status='discovered', checkpoint=NULL,
        stage=NULL, extraction_version=NULL, completed_at=NULL, last_error=NULL,
        last_attempt_at=NULL, attempt_count=0, updated_at=now() WHERE url=%s""", (url,))
    forget_saved_notice_progress(conn, url)
    for dataset_id in datasets:
        conn.execute("""UPDATE embedding_dataset SET
            completed_notices=(SELECT count(DISTINCT content_id) FROM content_chunk WHERE embedding_dataset_id=%s),
            total_notices=(SELECT count(DISTINCT content_id) FROM content_chunk WHERE embedding_dataset_id=%s),
            total_chunks=(SELECT count(*) FROM content_chunk WHERE embedding_dataset_id=%s),
            updated_at=now() WHERE embedding_dataset_id=%s""", (dataset_id,)*4)
    return {'ok': True, 'deleted_id': content_id, 'deleted_assets': assets, 'deleted_chunks': count}


def delete_stored_curriculum(source_code: str) -> dict | None:
    """Delete every saved intake atomically, including editorial revisions."""
    if not source_code.endswith('_curriculum'):
        raise ValueError('교과과정 자료만 전체 삭제할 수 있습니다.')
    with sync_pool.connection() as conn:
        source = conn.execute("SELECT source_id FROM source WHERE code=%s AND kind='academic' FOR UPDATE", (source_code,)).fetchone()
        if source is None:
            return None
        ids = [row[0] for row in conn.execute('SELECT content_id FROM content WHERE source_id=%s ORDER BY content_id FOR UPDATE', (source[0],)).fetchall()]
        if not ids:
            return None
        results = [_delete_stored_document(conn, content_id, preserve_shared=False) for content_id in ids]
        # Make the original source item collectable again as well as its years.
        conn.execute("""UPDATE crawl_url_state SET status='discovered',checkpoint=NULL,
            stage=NULL,extraction_version=NULL,completed_at=NULL,last_error=NULL,
            last_attempt_at=NULL,attempt_count=0,updated_at=now()
            WHERE source_id=%s""", (source[0],))
        conn.commit()
        return {'ok': True, 'deleted_ids': ids,
                'deleted_assets': sum(result['deleted_assets'] for result in results),
                'deleted_chunks': sum(result['deleted_chunks'] for result in results)}


def delete_documents_by_source(source_id: int) -> int:
    with sync_pool.connection() as conn:
        rows = conn.execute(
            "DELETE FROM content WHERE source_id = %s AND NOT EXISTS (SELECT 1 FROM content_editorial e WHERE e.content_id=content.content_id) RETURNING content_id",
            (source_id,),
        ).fetchall()
        conn.commit()
        return len(rows)


def _replace_periods(conn, notice_id: int, periods: list[Any]) -> None:
    if len(periods) > 1:
        raise ValueError("공지에는 대표 일정 한 건만 저장할 수 있습니다.")
    conn.execute("DELETE FROM notice_period WHERE notice_id = %s", (notice_id,))
    for order_idx, raw in enumerate(periods):
        period = _plain(raw)
        if period.get("kind") not in NOTICE_PERIOD_KINDS:
            raise ValueError(f"Unknown notice period kind: {period.get('kind')!r}")
        starts_on = _clean_date(period.get("starts_on"))
        ends_on = _clean_date(period.get("ends_on"))
        if starts_on is None and ends_on is None:
            continue
        for value in (starts_on, ends_on):
            if value is not None:
                date.fromisoformat(str(value))
        if starts_on is not None and ends_on is not None and str(ends_on) < str(starts_on):
            raise ValueError('일정 종료일은 시작일 이후여야 합니다.')
        conn.execute(
            """
            INSERT INTO notice_period
                (notice_id, kind, starts_on, ends_on, source_text,
                 confidence, inferred_year, order_idx)
            VALUES (%s, %s, %s, %s, %s, %s, %s, %s)
            """,
            (
                notice_id,
                period["kind"],
                starts_on,
                ends_on,
                str(period.get("source_text") or "").strip(),
                None,
                bool(period.get("inferred_year")),
                order_idx,
            ),
        )


def _replace_audiences(conn, notice_id: int, audiences: list[Any]) -> None:
    conn.execute("DELETE FROM notice_target WHERE notice_id = %s", (notice_id,))
    for order_idx, raw in enumerate(audiences):
        audience = _plain(raw)
        if audience.get("kind") not in NOTICE_AUDIENCE_KINDS:
            raise ValueError(f"Unknown notice audience kind: {audience.get('kind')!r}")
        if audience['kind'] == 'eligibility':
            continue  # Free text is source content, never a classification value.
        value = str(audience.get("value") or "").strip()
        if not value:
            continue
        conn.execute(
            """
            INSERT INTO notice_target
                (notice_id, kind, value, source_text, confidence, order_idx)
            VALUES (%s, %s, %s, %s, %s, %s)
            """,
            (
                notice_id,
                audience["kind"],
                value,
                str(audience.get("source_text") or "").strip(),
                None,
                order_idx,
            ),
        )



def _replace_topics(conn, content_id: int, values: list[str]) -> None:
    topics = sorted({value.strip() for value in values if value and value.strip()})
    conn.execute("DELETE FROM content_topic WHERE content_id = %s", (content_id,))
    if not topics:
        return
    conn.execute(
        "INSERT INTO topic(name) SELECT unnest(%s::text[]) ON CONFLICT (name) DO NOTHING",
        (topics,),
    )
    conn.execute(
        """
        INSERT INTO content_topic(content_id, topic_id)
        SELECT %s, topic_id FROM topic WHERE name = ANY(%s)
        """,
        (content_id, topics),
    )


def insert_document(
    source_id: int,
    url: str,
    title: str,
    content: str,
    category: str,
    summary: str | None = None,
    periods: list[Any] | None = None,
    audiences: list[Any] | None = None,
    audience: Any = None,
    extraction_version: str = CURRENT_NOTICE_EXTRACTION_VERSION,
    extra: dict | None = None,
    posted_at=None,
    is_pinned: bool = False,
    body_content: str | None = None,
    apply_registered_notice_history: bool = False,
    **_removed_legacy_fields,
) -> int:
    if category not in NOTICE_CATEGORIES:
        raise ValueError(f"Unknown category: {category!r}")
    posted_at = _clean_date(posted_at)
    from notice_metadata import NormalizedAudience, audience_rows, legacy_audience, with_source_department
    content_sha256 = hashlib.sha256(content.encode("utf-8")).hexdigest()
    with sync_pool.connection() as conn:
        existing = conn.execute("SELECT n.content_id,e.content_id FROM content n LEFT JOIN content_editorial e USING(content_id) WHERE n.url=%s FOR UPDATE OF n", (url,)).fetchone()
        if existing and existing[1] is not None:
            if apply_registered_notice_history:
                _reconcile_registered_notice_history(conn, [url])
                conn.commit()
            return existing[0]
        source = conn.execute('SELECT department,name,kind FROM source WHERE source_id=%s',(source_id,)).fetchone()
        if source[2]=='notice':
            normalized = NormalizedAudience.model_validate(_plain(audience)) if audience is not None else legacy_audience(audiences)
            normalized = with_source_department(normalized,source[0],source[1])
            extra = {**(extra or {}), 'notice_audience':normalized.model_dump(mode='json')}
            audiences = audience_rows(normalized)
        else:
            extra = {k:v for k,v in (extra or {}).items() if k!='notice_audience'}
            periods, audiences = [], []
            if extra.get('retrieval_mode')=='curriculum_sql':summary=None
        row = conn.execute(
            """
            INSERT INTO content
                (source_id, url, title, content, body_content, summary,
                 category_id, posted_at, is_pinned,
                 archived_at, archive_reason,
                 content_sha256, extraction_version,
                 extra, updated_at)
            VALUES
                (%s, %s, %s, %s, %s, %s,
                 (SELECT category_id FROM category WHERE name = %s), %s, %s,
                 NULL, NULL,
                 %s, %s, %s, now())
            ON CONFLICT (url) DO UPDATE SET
                source_id = EXCLUDED.source_id,
                title = EXCLUDED.title,
                content = EXCLUDED.content,
                body_content = EXCLUDED.body_content,
                summary = EXCLUDED.summary,
                category_id = EXCLUDED.category_id,
                series_key = NULL,
                posted_at = EXCLUDED.posted_at,
                is_pinned = EXCLUDED.is_pinned,
                archived_at = NULL,
                archive_reason = NULL,
                content_sha256 = EXCLUDED.content_sha256,
                extraction_version = EXCLUDED.extraction_version,
                extraction_confidence = NULL,
                extra = EXCLUDED.extra,
                updated_at = now()
            RETURNING content_id
            """,
            (
                source_id,
                url,
                title,
                content,
                body_content or content,
                summary,
                category,
                posted_at,
                is_pinned,
                content_sha256,
                extraction_version,
                json.dumps(extra, ensure_ascii=False) if extra else None,
            ),
        ).fetchone()
        assert row is not None
        notice_id = row[0]
        _replace_topics(conn, notice_id, [])
        _replace_periods(conn, notice_id, periods or [])
        _replace_audiences(conn, notice_id, audiences or [])
        if apply_registered_notice_history:
            _reconcile_registered_notice_history(conn, [url])
        conn.commit()
    print(f"✅ [{title}] notice 저장 완료 (id={notice_id})")
    return notice_id


def insert_assets(content_id: int, assets: list[dict]) -> None:
    from db.assets import payload, insert_blob
    from extractors.attachment_pages import source_document_locations
    from db.attachment_sources import SOURCE_KINDS
    # Validate every required file before replacing the previous set, but keep
    # only hashes in RAM. Hundreds of page images must not accumulate as bytes.
    digests, rendered_counts = [], {}
    for asset in assets:
        binary = payload(asset)
        digests.append(binary[1] if binary else None)
        if binary and asset["kind"] in SOURCE_KINDS:
            extra = dict(asset.get("extra") or {})
            name = asset.get("filename") or ""
            extra["document"] = source_document_locations(binary[0], name, extra.get("document"), native=Path(name).suffix.lower() == ".ppt")
            asset["extra"] = extra
        elif binary and asset["kind"] == "attachment_rendered_pdf":
            import pymupdf
            with pymupdf.open(stream=binary[0], filetype="pdf") as view:
                rendered_counts[binary[1]] = len(view)
        del binary
    # Count saved views once, without keeping hundreds of page PNGs in memory.
    from extractors.attachment_pages import pagination_metadata
    for asset in assets:
        if asset["kind"] not in SOURCE_KINDS:
            continue
        document = (asset.get("extra") or {}).get("document") or {}
        total = rendered_counts.get(document.get("view_sha256"))
        if total is not None:
            if document.get("format") in {"doc", "docx", "xls", "xlsx"} or Path(asset.get("filename") or "").suffix.lower() in {".doc", ".docx", ".xls", ".xlsx"}:
                document.update(page_count=total, page_basis="libreoffice_layout", pagination_status="available")
            elif document.get("slide_count") != total:
                document["pagination_status"] = "view_count_mismatch"
            document.pop("pagination_reason", None)
            document.update(pagination_metadata(asset.get("filename"), document))
    with sync_pool.connection() as conn:
        owner = conn.execute("SELECT n.content_id,e.content_id FROM content n LEFT JOIN content_editorial e USING(content_id) WHERE n.content_id=%s FOR UPDATE OF n", (content_id,)).fetchone()
        if owner and owner[1] is not None: return
        previous = conn.execute("""SELECT a.asset_id,a.kind,a.source_url,a.order_idx,b.sha256
            FROM content_asset a LEFT JOIN content_asset_blob b USING(asset_id)
            WHERE a.content_id=%s FOR UPDATE OF a""", (content_id,)).fetchall()
        retained = []
        for asset, digest in zip(assets, digests):
            identity = (asset["kind"], asset["source_url"], asset.get("order_idx", 0), digest)
            old = next((row for row in previous if tuple(row[1:]) == identity and row[0] not in retained), None)
            values = (asset.get("filename"), asset.get("mime_type"), asset.get("extracted_text", ""),
                      json.dumps(asset.get("extra") or {}, ensure_ascii=False))
            if old:
                conn.execute("""UPDATE content_asset SET filename=%s,mime_type=%s,extracted_text=%s,
                    extra=%s,storage_path=NULL WHERE asset_id=%s""", (*values, old[0]))
                retained.append(old[0])
                continue
            row = conn.execute(
                """
                INSERT INTO content_asset
                    (content_id, kind, filename, source_url, storage_path,
                     mime_type, extracted_text, order_idx, extra)
                VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s) RETURNING asset_id
                """,
                (
                    content_id,
                    asset["kind"],
                    asset.get("filename"),
                    asset["source_url"],
                    None,
                    asset.get("mime_type"),
                    asset.get("extracted_text", ""),
                    asset.get("order_idx", 0),
                    json.dumps(asset.get("extra") or {}, ensure_ascii=False),
                ),
            ).fetchone()
            binary = payload(asset)
            if (binary[1] if binary else None) != digest:
                raise ValueError("자산 검증 후 원본 파일이 변경됐습니다.")
            insert_blob(conn, row[0], binary)
            del binary
            retained.append(row[0])
        conn.execute("DELETE FROM content_asset WHERE content_id=%s AND NOT (asset_id=ANY(%s))", (content_id,retained))
        conn.commit()
    if assets:
        print(f"  ↳ asset {len(assets)}건 저장 완료")


def insert_chunks(content_id: int, chunks: list[tuple], *, connection=None, embedding=None, dataset_id=None) -> None:
    from embedding.datasets import ensure_dataset, mark_other_datasets_stale, record_incremental_completion

    embedding = embedding or load_settings()["embedding"]
    provider = embedding["provider"]
    model = embedding["model"]
    dimension = int(embedding["dimension"])
    dataset_id = dataset_id or ensure_dataset(embedding, status="ready")
    from contextlib import nullcontext
    with (nullcontext(connection) if connection is not None else sync_pool.connection()) as conn:
        if connection is None:
            owner = conn.execute("SELECT n.content_id,e.content_id FROM content n LEFT JOIN content_editorial e USING(content_id) WHERE n.content_id=%s FOR UPDATE OF n", (content_id,)).fetchone()
            if owner and owner[1] is not None: return
        source_assets = conn.execute("""SELECT a.asset_id,a.kind,a.filename,a.extra,a.source_url,b.sha256
            FROM content_asset a LEFT JOIN content_asset_blob b USING(asset_id)
            WHERE a.content_id=%s ORDER BY a.order_idx,a.asset_id""", (content_id,)).fetchall()
        conn.execute(
            "DELETE FROM content_chunk WHERE content_id = %s "
            "AND embedding_dataset_id = %s",
            (content_id, dataset_id),
        )
        for chunk in chunks:
            provenance = {}
            if len(chunk) == 3:
                idx, content, vector = chunk
                chunk_type = "body"
                attachment_name = None
            elif len(chunk) == 5:
                idx, content, vector, chunk_type, attachment_name = chunk
            else:
                idx, content, vector, chunk_type, attachment_name, provenance = chunk
            provenance = dict(provenance)
            segments = provenance.pop("_search_segments", [])
            provenance, source_asset_id = bind_chunk_source(provenance, source_assets)
            parent = conn.execute(
                """
                INSERT INTO content_chunk
                    (content_id, chunk_idx, content, chunk_type,
                     attachment_name, embedding, embedding_provider,
                     embedding_model, embedding_dimension, embedding_dataset_id, source_asset_id, provenance)
                VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s) RETURNING chunk_id
                """,
                (
                    content_id,
                    idx,
                    content,
                    chunk_type,
                    attachment_name,
                    vector,
                    provider,
                    model,
                    dimension,
                    dataset_id,
                    source_asset_id,
                    json.dumps(provenance, ensure_ascii=False),
                ),
            ).fetchone()[0]
            insert_search_segments(conn, parent, dataset_id, segments)
        record_incremental_completion(conn, dataset_id)
        if connection is None: conn.commit()
    if connection is None: mark_other_datasets_stale(dataset_id)
    if chunks:
        print(f"  ↳ chunk {len(chunks)}건 저장 완료")


def insert_search_segments(conn, parent_id, dataset_id, segments):
    for i, part in enumerate(segments):
        conn.execute("""INSERT INTO content_chunk_search
            (parent_chunk_id,embedding_dataset_id,segment_idx,content,embedding_text,provenance,embedding,error)
            VALUES (%s,%s,%s,%s,%s,%s,%s,%s)""",
            (parent_id,dataset_id,i,part['content'],part['embedding_text'],
             json.dumps(part['source'],ensure_ascii=False),part.get('embedding'),part.get('error')))


def bind_chunk_source(provenance, assets):
    """Resolve IDs after assets are persisted; never guess from a filename."""
    value = dict(provenance or {})
    matches = [a for a in assets if value.get("sha256") and str(a[5] or "") == value["sha256"]
               and a[2] == value.get("filename")]
    source_asset_id = matches[0][0] if len(matches) == 1 else value.get("asset_id")
    if matches and len(matches) == 1:
        value.update(asset_id=source_asset_id, download_url=f"/api/notice-attachments/{source_asset_id}/content",
                     source_url=matches[0][4])
        from extractors.attachment_pages import pagination_metadata
        metadata = pagination_metadata(value.get("filename"), (matches[0][3] or {}).get("document"))
        value.pop("page_count", None)
        value.pop("slide_count", None)
        value.update({k: metadata[k] for k in ("page_count", "slide_count", "count_status", "page_basis", "pagination_status", "page_lookup_supported", "page_image_supported") if k in metadata})
    markers = {}
    for asset in assets:
        figure = (asset[3] or {}).get("figure") or {}
        if figure.get("marker"):
            markers.setdefault(figure["marker"], []).append(asset[0])
    value["spans"] = [dict(span) for span in value.get("spans") or []]
    for span in value["spans"]:
        found = markers.get(span.get("figure_marker"), [])
        if len(found) == 1:
            span["figure_asset_id"] = found[0]
    return value, source_asset_id


_SEARCH_SELECT = """
    n.url,
    n.title,
    nc.content,
    1 - ({distance}) AS score,
    n.posted_at,
    period.starts_on,
    period.ends_on,
    cat.name AS category,
    audience.targets,
    ARRAY[]::text[] AS topics,
    s.code,
    s.name,
    n.content_type AS kind,
    s.department,
    n.summary,
    n.body_content,
    asset.names,
    asset.figures,
    nc.chunk_type, nc.attachment_name, nc.source_asset_id, nc.provenance,
    n.content_id, nc.embedding_text
"""

_SEARCH_JOINS = f"""
    FROM content_chunk_search_view nc
    JOIN published_content n ON n.content_id = nc.content_id
    JOIN source s ON s.source_id = n.source_id
    JOIN category cat ON cat.category_id = n.category_id
    {NOTICE_PERIOD_JOIN_SQL}
    LEFT JOIN LATERAL (
        SELECT array_agg(value ORDER BY order_idx) AS targets
        FROM notice_target
        WHERE notice_id = n.content_id
          AND kind IN ('grade', 'enrollment_status', 'student_level')
    ) audience ON true
    LEFT JOIN LATERAL (
        SELECT array_agg(filename ORDER BY order_idx)
               FILTER (
                   WHERE filename IS NOT NULL
                     AND kind NOT IN (
                         'attachment_hwp_structure','attachment_hwp_markdown',
                         'attachment_hwp_validation','attachment_hwp_image',
                         'attachment_document_image','attachment_rendered_pdf',
                         'attachment_hwp_binary','inline_image'
                     )
               ) AS names,
               jsonb_agg(
                   jsonb_build_object(
                       'asset_id', asset_id,
                       'number', (extra->'figure'->>'number')::int,
                       'label', extra->'figure'->>'label',
                       'marker', extra->'figure'->>'marker',
                       'sha256', extra->'figure'->>'sha256',
                       'scope', extra->'figure'->>'scope',
                       'filename', filename,
                       'description', extra->'analysis'->>'description',
                       'context', extra->'figure'->>'context',
                       'page_number', extra->'figure'->'pageNumber',
                       'page_span', extra->'figure'->'pageSpan',
                       'slide_number', extra->'figure'->'slideNumber',
                       'url', '/api/notice-assets/' || asset_id || '/content'
                   ) ORDER BY (extra->'figure'->>'number')::int
               ) FILTER (
                   WHERE kind IN ('attachment_hwp_image','attachment_document_image','inline_image')
                     AND extra->'figure'->>'number' IS NOT NULL
                     AND (
                         nc.attachment_name IS NULL
                         OR extra->>'parentAttachment' IS NULL
                         OR nc.attachment_name LIKE (extra->>'parentAttachment') || '%%'
                     )
                     AND COALESCE(extra->'analysis'->>'contextMatch','uncertain') <> 'unrelated'
                     AND COALESCE(extra->'analysis'->>'requiresReview','false') <> 'true'
                     AND COALESCE(extra->'analysis'->>'status','complete') = 'complete'
               ) AS figures
        FROM content_asset
        WHERE content_id = n.content_id
    ) asset ON true
"""


def search_chunks(
    query_embedding: list[float],
    major: str | None = None,
    categories: list[str] | None = None,
    limit: int | None = 10,
    distinct_by_doc: bool = False,
    time_scope: str = "current",
    year: int | None = None,
    content_ids: list[int] | None = None,
    content_type: str | None = None,
    latest_only: bool = False,
    departments: list[str] | None = None,
    grades: list[int] | None = None,
    status: str = "any",
    keywords: list[str] | None = None,
    keyword_boost: float = 0.0,
    student_levels: list[str] | None = None,
    enrollment_statuses: list[str] | None = None,
    embedding_settings: dict | None = None,
):
    embedding = embedding_settings if embedding_settings is not None else load_settings()["embedding"]
    dimension = int(embedding["dimension"])
    distance_sql = (
        f"nc.embedding::vector({dimension}) <=> %s::vector({dimension})"
    )
    search_select = _SEARCH_SELECT.format(distance=distance_sql)
    conditions: list[str] = [
        "nc.embedding IS NOT NULL",
        "nc.embedding_provider = %s",
        "nc.embedding_model = %s",
        "nc.embedding_dimension = %s",
        "COALESCE(n.extra->>'retrieval_mode', '') <> 'curriculum_sql'",
        "NOT COALESCE(n.extra ? 'curriculum', false)",
    ]
    params: list[Any] = [
        query_embedding,
        embedding["provider"],
        embedding["model"],
        dimension,
    ]
    if embedding["provider"] == "mlx":
        from embedding.datasets import dataset_key
        _, _, _, base_url, chunk_size, overlap = dataset_key(embedding)
        conditions.append("""EXISTS (SELECT 1 FROM embedding_dataset d
            WHERE d.embedding_dataset_id=nc.embedding_dataset_id
              AND d.base_url=%s AND d.chunk_size=%s AND d.chunk_overlap=%s)""")
        params.extend([base_url, chunk_size, overlap])
    if latest_only:
        # Retain usable vectors while a replacement dataset is being generated.
        # A complete, explicitly selected dataset is also usable after rollback.
        conditions.append("""(EXISTS (SELECT 1 FROM embedding_dataset d
            WHERE d.embedding_dataset_id=nc.embedding_dataset_id AND d.status='ready'
              AND d.completed_at IS NOT NULL)
            OR nc.embedding_dataset_id=(SELECT c.embedding_dataset_id
                FROM content_chunk c JOIN embedding_dataset d USING(embedding_dataset_id)
                WHERE c.content_id=n.content_id AND
                    (d.status NOT IN ('building','failed') OR d.embedding_dataset_id=nc.embedding_dataset_id)
                ORDER BY c.created_at DESC,c.chunk_id DESC LIMIT 1))""")

    if time_scope == "current":
        conditions.append("n.archived_at IS NULL")
    elif time_scope == "historical":
        conditions.append("n.archived_at IS NOT NULL")
    elif time_scope != "all":
        raise ValueError(f"Unknown time scope: {time_scope!r}")
    if categories:
        conditions.append("cat.name = ANY(%s)")
        params.append(categories)
    if content_type:
        if content_type not in {"notice", "academic"}:
            raise ValueError(f"Unknown content type: {content_type!r}")
        conditions.append("n.content_type = %s")
        params.append(content_type)
    selected_departments = department_match_names(departments or ([major] if major else []))
    if selected_departments:
        conditions.append(
            """
            (s.department = ANY(%s) OR s.department = '공통' OR s.department IS NULL)
            AND (
                NOT EXISTS (
                    SELECT 1 FROM notice_target ad
                    WHERE ad.notice_id = n.content_id AND ad.kind = 'department'
                )
                OR EXISTS (
                    SELECT 1 FROM notice_target ad
                    WHERE ad.notice_id = n.content_id
                      AND ad.kind = 'department'
                      AND ad.value = ANY(%s)
                )
            )
            """
        )
        params.extend([selected_departments, selected_departments])
    if grades:
        conditions.append("""(NOT EXISTS (SELECT 1 FROM notice_target ag
            WHERE ag.notice_id=n.content_id AND ag.kind='grade') OR EXISTS (
            SELECT 1 FROM notice_target ag WHERE ag.notice_id=n.content_id
            AND ag.kind='grade' AND ag.value=ANY(%s)))""")
        params.append([value for grade in grades for value in (f"{grade}학년", str(grade))])
    from notice_metadata import audience_filters
    for kind, values in audience_filters(student_levels,enrollment_statuses):
        conditions.append(f"""(NOT EXISTS (SELECT 1 FROM notice_target t WHERE t.notice_id=n.content_id AND t.kind='{kind}')
            OR EXISTS (SELECT 1 FROM notice_target t WHERE t.notice_id=n.content_id AND t.kind='{kind}' AND t.value=ANY(%s)))""")
        params.append(values)
    if status != "any":
        condition, dates = notice_status_condition(status, notice_today())
        conditions.append(condition)
        params.extend(dates)
    if year is not None:
        if year < 2000 or year > 2200:
            raise ValueError("year must be between 2000 and 2200")
        conditions.append("n.posted_at >= %s AND n.posted_at < %s")
        params.extend([date(year, 1, 1), date(year + 1, 1, 1)])
    if content_ids:
        conditions.append("n.content_id = ANY(%s)")
        params.append(content_ids)

    where = " AND ".join(conditions) if conditions else "true"
    if keywords:
        from db.keyword_search import normalize_keywords, SOURCE_TEXT
        terms = normalize_keywords(keywords)
        if distinct_by_doc:
            raise ValueError('키워드 청크 점수는 문서별 축약 없이 조회하세요.')
        direct, titles, direct_params, title_params = [], [], [], []
        for term in terms:
            pattern = '%' + term.replace('\\', '\\\\').replace('%', '\\%').replace('_', '\\_') + '%'
            direct.append(f'CASE WHEN normalize({SOURCE_TEXT}, NFKC) ILIKE %s THEN %s::text ELSE NULL END')
            titles.append('CASE WHEN normalize(n.title, NFKC) ILIKE %s THEN %s::text ELSE NULL END')
            direct_params.extend([pattern, term]); title_params.extend([pattern, term])
        query = f"""WITH raw_matches AS MATERIALIZED (
            SELECT {search_select}, array_remove(ARRAY[{','.join(direct)}],NULL) AS chunk_kw_matches,
                   array_remove(ARRAY[{','.join(titles)}],NULL) AS title_kw_matches, nc.chunk_id AS search_id
            {_SEARCH_JOINS} WHERE {where}
        ), metrics AS (
            SELECT raw_matches.*, cardinality(chunk_kw_matches) AS chunk_direct_match_count,
                   cardinality(title_kw_matches) AS title_match_count,
                   CASE WHEN cardinality(chunk_kw_matches)=0 THEN 0
                        WHEN chunk_type='body' THEN 2 WHEN chunk_type='attachment' THEN 1 ELSE 0 END AS location_tier
            FROM raw_matches
        ) SELECT metrics.*, score + %s * chunk_direct_match_count / %s AS hybrid_score
          FROM metrics ORDER BY hybrid_score DESC, score DESC, content_id, search_id LIMIT %s"""
        # SELECT-vector, SELECT-keywords, WHERE-filters, outer boost and limit.
        params = [params[0], *direct_params, *title_params, *params[1:],
                  keyword_boost, float(len(terms)), limit]
    elif distinct_by_doc:
        query = f"""
            WITH candidates AS (
                SELECT {search_select},
                       row_number() OVER (
                           PARTITION BY n.content_id
                           ORDER BY {distance_sql}
                       ) AS document_rank
                {_SEARCH_JOINS}
                WHERE {where}
            )
            SELECT url, title, content, score, posted_at, starts_on, ends_on,
                   category, targets, topics, code, name, kind, department,
                   summary, body_content, names, figures,
                   chunk_type, attachment_name, source_asset_id, provenance, content_id
            FROM candidates
            WHERE document_rank = 1
            ORDER BY score DESC
            LIMIT %s
        """
        params.insert(1, query_embedding)
    else:
        query = f"""
            SELECT {search_select}
            {_SEARCH_JOINS}
            WHERE {where}
            ORDER BY {distance_sql}, n.content_id, nc.chunk_idx
            LIMIT %s
        """
        params.append(query_embedding)
    if not keywords:
        params.append(limit)

    with sync_pool.connection() as conn:
        return conn.execute(query, params).fetchall()


def get_document_content(
    url: str,
    category: str | None = None,
    content_type: str | None = None,
) -> str | None:
    conditions = ["n.url = %s"]
    params: list[Any] = [url]
    if category:
        conditions.append("cat.name = %s")
        params.append(category)
    if content_type:
        if content_type not in {"notice", "academic"}:
            raise ValueError(f"Unknown content type: {content_type!r}")
        conditions.append("n.content_type = %s")
        params.append(content_type)
    with sync_pool.connection() as conn:
        row = conn.execute(
            f"""SELECT n.content FROM published_content n
                JOIN source s ON s.source_id=n.source_id
                JOIN category cat ON cat.category_id=n.category_id
                WHERE {' AND '.join(conditions)}""",
            params,
        ).fetchone()
        return row[0] if row else None


def get_stored_document(content_id: int | None = None, url: str | None = None,
                        content_type: str = "all") -> dict | None:
    """Read one notice or academic document with its original asset locations."""
    if content_id is None and not url:
        raise ValueError("자료 ID 또는 URL이 필요합니다.")
    if content_type not in {"notice", "academic", "all"}:
        raise ValueError("잘못된 content_type입니다.")
    conditions, params = ["n.content_type IN ('notice','academic')"], []
    if content_type != "all":
        conditions.append("n.content_type=%s")
        params.append(content_type)
    if content_id is not None:
        conditions.append("n.content_id=%s")
        params.append(content_id)
    if url:
        conditions.append("n.url=%s")
        params.append(url)
    with sync_pool.connection() as conn:
        row = conn.execute(f"""SELECT n.content_id,n.url,n.title,n.summary,n.content,n.body_content,
            cat.name,s.name,s.department,n.posted_at,n.content_type,
            n.extra->>'retrieval_mode', n.extra->'curriculum'->'admission_year_start',n.extra
            FROM published_content n JOIN category cat USING(category_id) JOIN source s USING(source_id)
            WHERE {' AND '.join(conditions)}""", params).fetchone()
        if not row:
            return None
        assets = conn.execute("""SELECT asset_id,filename,extra FROM content_asset
            WHERE content_id=%s
            ORDER BY order_idx,asset_id""", (row[0],)).fetchall()
    figures = []
    for asset_id, filename, extra in assets:
        extra = extra or {}
        figure, analysis = extra.get("figure") or {}, extra.get("analysis") or {}
        if (not figure.get("number") or analysis.get("requiresReview")
                or analysis.get("contextMatch") == "unrelated" or analysis.get("status", "complete") != "complete"):
            continue
        figures.append({"asset_id": asset_id, "number": figure["number"], "marker": figure.get("marker"),
                        "label": figure.get("label"), "filename": filename, "sha256": figure.get("sha256"),
                        "description": analysis.get("description"), "context": figure.get("context"),
                        "page_number": figure.get("pageNumber"), "page_span": figure.get("pageSpan"),
                        "slide_number": figure.get("slideNumber"), "parent_attachment": extra.get("parentAttachment")})
    from db.attachment_sources import list_attachments
    result = {"content_id": row[0], "source_kind": row[10], "url": row[1], "title": row[2], "summary": row[3],
            "content": row[4] or "", "body_content": row[5] or "", "category": row[6],
            "source_name": row[7], "source_department": row[8], "posted_at": row[9],
            "figures": figures, "attachments": list_attachments(row[1])}
    from office_engine.blocks import normalize,build,walk
    from extractors.source_document import build_document
    stored_extra=row[13] if len(row)>13 and isinstance(row[13],dict) else {}
    body_text = row[5] or row[4] or ""
    if stored_extra.get("document"):
        body = normalize(stored_extra["document"])
    elif stored_extra.get("content_format") == "markdown_with_structured_tables":
        from crawlers.methods.static_page import static_page_document

        body = static_page_document(body_text, stored_extra.get("tables") or [])
    else:
        body = build_document(body_text)
    blocks=list(body['blocks'])
    image_assets={str((extra or {}).get('figure',{}).get('sha256')):aid for aid,name,extra in assets if (extra or {}).get('figure')}
    for aid,name,extra in assets:
        stored=(extra or {}).get('document')
        if not stored or not stored.get('blocks'):continue
        attachment=normalize(stored)
        for source in attachment['blocks']:
            block={**source,'attachment_id':aid,'attachment_name':name}
            for nested in walk([block]):
                if nested['kind']!='figure':continue
                image=nested.get('image') or {};asset_id=image_assets.get(str(image.get('sha256')))
                if asset_id:nested['image']={**image,'asset_id':asset_id,'parent_attachment':name,'page_number':nested.get('page_start'),'slide_number':nested.get('slide_number')}
            blocks.append(block)
    for block in walk(blocks):
        if block['kind']=='figure':
            image=block.get('image') or {};aid=image_assets.get(str(image.get('sha256')))
            if aid:block['image']={**image,'asset_id':aid}
    result['blocks']=build(blocks,filename='')['blocks']
    if row[10] == "notice":
        result["notice_id"] = row[0]
    if len(row) > 12 and row[11] == 'curriculum_sql':
        result.update(retrieval_mode='curriculum_sql', curriculum_admission_year=row[12])
    return result



class NumberedDocuments(NamedTuple):
    page: int
    total_pages: int
    rows: list[tuple]


def get_documents(
    category: str | None = None,
    major: str | None = None,
    kind: str | None = None,
    department: str | None = None,
    limit: int = 30,
    cursor_ts=None,
    cursor_url: str | None = None,
    exclude_codes=None,
    time_scope: str = "current",
    categories: list[str] | None = None,
    notice_scope: str = "all",
    departments: list[str] | None = None,
    q: str | None = None,
    status: str = "any",
    date_from: date | None = None,
    date_to: date | None = None,
    sort: str = "posted_desc",
    cursor_rank: int | None = None,
    as_of: date | None = None,
    content_id: int | None = None,
    page: int | None = None,
):
    posted_at = "COALESCE(n.posted_at::timestamp, n.crawled_at)"
    sort_options = {
        "default": (posted_at, "DESC"),
        "posted_desc": (posted_at, "DESC"),
        "posted_asc": (posted_at, "ASC"),
        "collected_desc": ("n.crawled_at", "DESC"),
        "collected_asc": ("n.crawled_at", "ASC"),
    }
    if sort not in sort_options:
        raise ValueError("Unknown notice sort")
    sort_expr, direction = sort_options[sort]
    as_of = as_of or notice_today()
    ranked = sort == "default"
    if notice_scope not in {"all", "common", "department"}:
        raise ValueError("Unknown notice scope")
    if any(value not in NOTICE_CATEGORIES for value in (categories or [])):
        raise ValueError("Unknown notice category")
    conditions: list[str] = []
    params: list[Any] = []
    if content_id is not None:
        conditions.append("n.content_id = %s")
        params.append(content_id)
    if time_scope == "current":
        conditions.append("n.archived_at IS NULL")
    elif time_scope == "historical":
        conditions.append("n.archived_at IS NOT NULL")
    elif time_scope != "all":
        raise ValueError(f"Unknown time scope: {time_scope!r}")
    if category:
        conditions.append("cat.name = %s")
        params.append(category)
    if categories:
        conditions.append("cat.name = ANY(%s)")
        params.append(categories)
    if notice_scope == "common":
        conditions.append("COALESCE(s.department, '') IN ('', '공통')")
    elif notice_scope == "all" and departments:
        conditions.append("(COALESCE(s.department, '') IN ('', '공통') OR s.department = ANY(%s))")
        params.append(department_match_names(departments))
    elif notice_scope == "department":
        conditions.append("COALESCE(s.department, '') NOT IN ('', '공통')")
        if departments:
            conditions.append("s.department = ANY(%s)")
            params.append(department_match_names(departments))
    if q and q.strip():
        conditions.append("strpos(lower(concat_ws(' ', n.title, n.summary, n.content)), lower(%s)) > 0")
        params.append(q.strip())
    if status != "any":
        status_sql, status_params = notice_status_condition(status, as_of)
        conditions.append(status_sql)
        params.extend(status_params)
    if date_from:
        conditions.append("n.posted_at >= %s")
        params.append(date_from)
    if date_to:
        conditions.append("n.posted_at <= %s")
        params.append(date_to)
    if major:
        conditions.append(
            "(s.department = ANY(%s) OR s.department = '공통' OR s.department IS NULL)"
        )
        params.append(department_match_names([major]))
    if kind:
        conditions.append("n.content_type = %s")
        params.append(kind)
    if department:
        conditions.append("s.department = ANY(%s)")
        params.append(department_match_names([department]))
    if cursor_ts is not None and cursor_url is not None:
        if ranked:
            conditions.append(f"(deadline_order.rank, {sort_expr}, n.url) < (%s, %s, %s)")
            params.extend([cursor_rank, cursor_ts, cursor_url])
        else:
            conditions.append(f"({sort_expr}, n.url) {'<' if direction == 'DESC' else '>'} (%s, %s)")
            params.extend([cursor_ts, cursor_url])
    if exclude_codes:
        conditions.append("s.code <> ALL(%s)")
        params.append(list(exclude_codes))

    where = " AND ".join(conditions) if conditions else "true"
    rank_select = ", deadline_order.rank" if ranked else ""
    body_select = ", n.body_content, n.extra->'document'" if content_id is not None else ""
    rank_order = "deadline_order.rank DESC, " if ranked else ""
    rank_join = ""
    sort_params = []
    if ranked:
        closed, sort_params = notice_status_condition("closed", as_of)
        rank_join = f"CROSS JOIN LATERAL (SELECT CASE WHEN {closed} THEN 0 ELSE 1 END AS rank) deadline_order"
    list_columns = """
            n.url, n.title, n.content, n.posted_at,
            period.starts_on, period.ends_on, cat.name AS category,
            audience.targets, ARRAY[]::text[] AS topics,
            s.code, s.name, n.content_type, s.department, n.summary, n.content_id
    """
    source = f"""
        FROM published_content n
        JOIN source s ON s.source_id = n.source_id
        JOIN category cat ON cat.category_id = n.category_id
        {NOTICE_PERIOD_JOIN_SQL}
    """
    audience = """
        LEFT JOIN LATERAL (
            SELECT array_agg(value ORDER BY order_idx) AS targets
            FROM notice_target
            WHERE notice_id = n.content_id
              AND kind IN ('grade', 'enrollment_status', 'student_level')
        ) audience ON true
    """
    if page is not None:
        # Count and select against the same snapshot. Only read the list payload
        # for the selected page, even when the filters match thousands of notices.
        order = f"{'rank DESC, ' if ranked else ''}sort_ts {direction} NULLS LAST, url {direction}"
        picked_order = f"{'picked.rank DESC, ' if ranked else ''}picked.sort_ts {direction} NULLS LAST, picked.url {direction}"
        query = f"""
            WITH matching AS (
                SELECT n.content_id, n.url, {sort_expr} AS sort_ts{rank_select}
                {source}
                {rank_join}
                WHERE {where}
            ), totals AS (
                SELECT (COUNT(*) + %s - 1) / %s AS total_pages FROM matching
            ), page_info AS (
                SELECT LEAST(%s, GREATEST(1, total_pages)) AS page, total_pages FROM totals
            )
            SELECT page_info.page, page_info.total_pages, items.*
            FROM page_info
            LEFT JOIN LATERAL (
                SELECT * FROM matching
                ORDER BY {order}
                LIMIT %s OFFSET ((page_info.page - 1) * %s)
            ) picked ON true
            LEFT JOIN LATERAL (
                SELECT {list_columns}
                {source}
                {audience}
                WHERE n.content_id = picked.content_id
            ) items ON true
            ORDER BY {picked_order}
        """
        with sync_pool.connection() as conn:
            rows = conn.execute(query, [*sort_params, *params, limit, limit, page, limit, limit]).fetchall()
        return NumberedDocuments(rows[0][0], rows[0][1], [row[2:] for row in rows if row[2] is not None])

    query = f"""
        SELECT {list_columns}, {sort_expr} AS sort_ts{rank_select}{body_select}
        {source}
        {rank_join}
        {audience}
        WHERE {where}
        ORDER BY {rank_order}sort_ts {direction} NULLS LAST, n.url {direction}
        LIMIT %s
    """
    params.append(limit)
    with sync_pool.connection() as conn:
        return conn.execute(query, [*sort_params, *params]).fetchall()


def home_notice_revision(major: str | None, exclude_codes: Collection[str] = ()) -> str:
    """Return a compact revision for the current home notice candidates."""
    conditions = ["n.content_type = 'notice'", "n.archived_at IS NULL"]
    params: list[Any] = []
    if major:
        conditions.append("(s.department = ANY(%s) OR s.department = '공통' OR s.department IS NULL)")
        params.append(department_match_names([major]))
    if exclude_codes:
        conditions.append("s.code <> ALL(%s)")
        params.append(list(exclude_codes))
    where = " AND ".join(conditions)
    with sync_pool.connection() as conn:
        row = conn.execute(
            f"""
            SELECT COUNT(*), COALESCE(MAX(n.updated_at), 'epoch'::timestamptz), COALESCE(MAX(n.content_id), 0)
            FROM published_content n
            JOIN source s ON s.source_id = n.source_id
            WHERE {where}
            """,
            params,
        ).fetchone()
    count, updated_at, content_id = row
    return f"{count}:{updated_at.isoformat()}:{content_id}"


def list_content_for_scan(
    categories: list[str] | None = None,
    status: str = "any",
    as_of: date | None = None,
    time_scope: str = "current",
    departments: list[str] | None = None,
    grades: list[int] | None = None,
    year: int | None = None,
    topic: str | None = None,
    sort: str = "posted_at",
    offset: int = 0,
    page_size: int = 30,
    content_type: str | None = None,
    *,
    count_only: bool = False,
    keywords: list[str] | None = None,
    match_mode: str = "all",
    student_levels: list[str] | None = None,
    enrollment_statuses: list[str] | None = None,
) -> dict:
    """조건별 복수 값은 OR, 조건 사이는 AND로 필터·집계한다. 임베딩은 사용하지 않는다."""
    as_of = as_of or notice_today()
    if any(type(grade) is not int or grade not in {1, 2, 3, 4} for grade in (grades or [])):
        raise ValueError("grades must be integers between 1 and 4")
    categories = list(dict.fromkeys(categories or []))
    departments = list(dict.fromkeys(departments or []))
    grades = list(dict.fromkeys(grades or []))
    if any(category not in NOTICE_CATEGORIES for category in categories):
        raise ValueError(f"Unknown categories: {categories!r}")
    if status not in {"any", "open", "in_progress", "upcoming", "closed"}:
        raise ValueError(f"Unknown notice status: {status!r}")
    if time_scope not in {"current", "historical", "all"}:
        raise ValueError(f"Unknown time scope: {time_scope!r}")
    if sort not in {"posted_at", "start_date", "end_date"}:
        raise ValueError(f"Unknown scan sort: {sort!r}")
    if year is not None and (year < 2000 or year > 2200):
        raise ValueError("year must be between 2000 and 2200")
    offset = max(0, int(offset))
    page_size = max(1, min(int(page_size), 50))

    conditions: list[str] = []
    params: list[Any] = []
    if time_scope == "current":
        conditions.append("n.archived_at IS NULL")
    elif time_scope == "historical":
        conditions.append("n.archived_at IS NOT NULL")
    if categories:
        conditions.append("cat.name = ANY(%s)")
        params.append(categories)
    if status != "any":
        status_sql, status_params = notice_status_condition(status, as_of)
        conditions.append(status_sql)
        params.extend(status_params)
    if departments:
        conditions.append(
            """
            (s.department = ANY(%s) OR s.department = '공통' OR s.department IS NULL)
            AND (
                NOT EXISTS (
                    SELECT 1 FROM notice_target ad
                    WHERE ad.notice_id = n.content_id AND ad.kind = 'department'
                )
                OR EXISTS (
                    SELECT 1 FROM notice_target ad
                    WHERE ad.notice_id = n.content_id
                      AND ad.kind = 'department'
                      AND ad.value = ANY(%s)
                )
            )
            """
        )
        matching_departments = department_match_names(departments)
        params.extend([matching_departments, matching_departments])
    if grades:
        conditions.append(
            """
            (
                NOT EXISTS (
                    SELECT 1 FROM notice_target ag
                    WHERE ag.notice_id = n.content_id AND ag.kind = 'grade'
                )
                OR EXISTS (
                    SELECT 1 FROM notice_target ag
                    WHERE ag.notice_id = n.content_id
                      AND ag.kind = 'grade'
                      AND ag.value = ANY(%s)
                )
            )
            """
        )
        params.append([value for grade in grades for value in (f"{grade}학년", str(grade))])
    from notice_metadata import audience_filters
    for kind, values in audience_filters(student_levels,enrollment_statuses):
        conditions.append(f"""(NOT EXISTS (SELECT 1 FROM notice_target t WHERE t.notice_id=n.content_id AND t.kind='{kind}')
            OR EXISTS (SELECT 1 FROM notice_target t WHERE t.notice_id=n.content_id AND t.kind='{kind}' AND t.value=ANY(%s)))""")
        params.append(values)
    if year:
        conditions.append("n.posted_at >= %s AND n.posted_at < %s")
        params.extend([date(year, 1, 1), date(year + 1, 1, 1)])
    if topic:
        conditions.append(
            "(n.title ILIKE %s OR COALESCE(n.summary, '') ILIKE %s "
            "OR n.content ILIKE %s)"
        )
        params.extend([f"%{topic}%"] * 3)
    if keywords:
        from db.keyword_search import normalize_keywords
        if match_mode not in {"all", "any"}:
            raise ValueError("match_mode must be all or any")
        matches = []
        for term in normalize_keywords(keywords):
            pattern = "%" + term.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
            matches.append("""(normalize(n.title, NFKC) ILIKE %s OR normalize(COALESCE(n.summary,''), NFKC) ILIKE %s
                OR normalize(n.content, NFKC) ILIKE %s OR EXISTS (SELECT 1 FROM content_asset a
                WHERE a.content_id=n.content_id AND a.kind LIKE 'attachment_%%'
                  AND normalize(a.extracted_text, NFKC) ILIKE %s))""")
            params.extend([pattern] * 4)
        conditions.append("(" + (" AND " if match_mode == "all" else " OR ").join(matches) + ")")
    if content_type:
        if content_type not in {"notice", "academic"}:
            raise ValueError(f"Unknown content type: {content_type!r}")
        conditions.append("n.content_type = %s")
        params.append(content_type)

    where = " AND ".join(conditions) if conditions else "true"
    order_by = {
        "posted_at": "n.posted_at DESC NULLS LAST, n.content_id DESC",
        "start_date": "period.starts_on ASC NULLS LAST, n.posted_at DESC NULLS LAST",
        "end_date": "period.ends_on ASC NULLS LAST, n.posted_at DESC NULLS LAST",
    }[sort]
    base_from = f"""
        FROM published_content n
        JOIN source s ON s.source_id = n.source_id
        JOIN category cat ON cat.category_id = n.category_id
        {NOTICE_PERIOD_JOIN_SQL}
        WHERE {where}
    """

    with sync_pool.connection() as conn:
        total = conn.execute(
            f"SELECT count(*) {base_from}",
            params,
        ).fetchone()[0]
        if count_only:
            return {"total": int(total), "offset": 0, "returned": 0,
                    "as_of": as_of.isoformat(), "time_scope": time_scope,
                    "status": status, "source_kind": content_type, "items": []}
        rows = conn.execute(
            f"""
            SELECT
                n.content_id, n.url, n.title, n.summary, cat.name AS category,
                ARRAY[]::text[] AS topics,
                NULL::text AS series_key, n.posted_at, n.archived_at,
                period.starts_on, period.ends_on,
                s.code, s.name, s.department,
                CASE WHEN period.period_id IS NULL THEN '[]'::jsonb
                ELSE jsonb_build_array(jsonb_build_object(
                    'kind', period.kind,
                    'starts_on', period.starts_on,
                    'ends_on', period.stored_ends_on,
                    'source_text', period.source_text,
                    'inferred_year', period.inferred_year
                )) END AS periods,
                COALESCE(
                    (
                        SELECT jsonb_agg(
                            jsonb_build_object(
                                'kind', a.kind,
                                'value', a.value,
                                'source_text', a.source_text
                            )
                            ORDER BY a.order_idx
                        )
                        FROM notice_target a
                        WHERE a.notice_id = n.content_id
                          AND a.kind IN ('grade','department','enrollment_status','student_level')
                    ),
                    '[]'::jsonb
                ) AS audiences,
                n.content_type
            {base_from}
            ORDER BY {order_by}
            OFFSET %s
            LIMIT %s
            """,
            [*params, offset, page_size],
        ).fetchall()

    items = []
    for row in rows:
        items.append(
            {
                "id": row[0],
                "url": row[1],
                "title": row[2],
                "summary": row[3],
                "category": row[4],
                "posted_at": row[7].isoformat() if row[7] else None,
                "archived": row[8] is not None,
                "application_start": row[9].isoformat() if row[9] else None,
                "application_end": row[10].isoformat() if row[10] else None,
                "source_code": row[11],
                "source_name": row[12],
                "department": row[13],
                "periods": list(row[14] or []),
                "audiences": list(row[15] or []),
                "source_kind": row[16] if len(row) > 16 else content_type,
            }
        )
    return {
        "total": int(total),
        "offset": offset,
        "returned": len(items),
        "as_of": as_of.isoformat(),
        "time_scope": time_scope,
        "status": status,
        "source_kind": content_type,
        "items": items,
    }


__all__ = [
    "archive_documents",
    "sync_pinned_urls",
    "upsert_source",
    "document_exists",
    "document_is_current",
    "select_crawl_records",
    "mark_crawl_url_completed",
    "mark_crawl_url_failed",
    "CURRENT_NOTICE_EXTRACTION_VERSION",
    "delete_documents_by_source",
    "insert_document",
    "insert_assets",
    "insert_chunks",
    "search_chunks",
    "get_document_content",
    "get_documents",
    "list_content_for_scan",
]


def registered_detail_urls(source_id: int, urls) -> dict[str, dict]:
    """Only registered URLs belonging to this source may enter exact-detail crawling."""
    with sync_pool.connection() as conn:
        rows = conn.execute(
            "SELECT c.url,c.title,EXISTS(SELECT 1 FROM content n WHERE n.url=c.url),c.is_pinned "
            "FROM crawl_url_state c WHERE c.source_id=%s AND c.url=ANY(%s)",
            (source_id, list(urls)),
        ).fetchall()
    return {str(url): {"title": title, "stored": stored, "is_pinned": pinned}
            for url, title, stored, pinned in rows}
