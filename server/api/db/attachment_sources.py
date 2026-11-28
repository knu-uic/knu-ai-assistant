"""Original attachments and their stored pagination metadata/view references."""
from __future__ import annotations
from pathlib import Path

from db.pool import sync_pool
from db.assets import verify, payload
from extractors.attachment_pages import original_document_metadata, pagination_metadata

SOURCE_KINDS = {"attachment_pdf", "attachment_docx", "attachment_ppt", "attachment_hwp",
                "attachment_hwpx", "attachment_xlsx", "attachment_image", "attachment_zip", "inline_image"}


def attachment_document_id(asset_id):
    """Resolve a published attachment's owning document without loading its bytes."""
    with sync_pool.connection() as conn:
        row = conn.execute("""SELECT a.content_id
            FROM published_attachment_asset a JOIN content n USING(content_id)
            WHERE a.asset_id=%s AND n.content_type IN ('notice','academic') AND a.kind=ANY(%s)""",
                           (asset_id, sorted(SOURCE_KINDS))).fetchone()
    return row[0] if row else None


def excel_sources(asset_ids):
    """Resolve only published XLS/XLSX references, before loading any bytes."""
    if not asset_ids:
        return []
    with sync_pool.connection() as conn:
        rows = conn.execute("""SELECT a.asset_id,a.filename,a.content_id
            FROM published_attachment_asset a JOIN content n USING(content_id)
            WHERE a.asset_id=ANY(%s) AND a.kind=ANY(%s)
              AND n.content_type IN ('notice','academic')
              AND lower(a.filename) ~ '[.](xls|xlsx)$'
            ORDER BY a.asset_id""", (list(asset_ids), sorted(SOURCE_KINDS))).fetchall()
    return [{'attachment_id': aid, 'filename': name, 'content_id': cid} for aid, name, cid in rows]


def list_attachments(url):
    with sync_pool.connection() as conn:
        rows = conn.execute("""SELECT a.asset_id,a.kind,a.filename,a.source_url,a.mime_type,a.extra,b.sha256,n.content_id,
            EXISTS (SELECT 1 FROM content_asset v JOIN content_asset_blob vb USING(asset_id)
                WHERE v.content_id=a.content_id AND v.kind='attachment_rendered_pdf'
                  AND vb.sha256=a.extra->'document'->>'view_sha256'
                  AND v.extra->>'parentAttachment'=a.filename)
            FROM published_attachment_asset a JOIN content n USING(content_id)
            LEFT JOIN content_asset_blob b USING(asset_id)
            WHERE n.url=%s AND n.content_type IN ('notice','academic') AND a.kind=ANY(%s)
            ORDER BY a.order_idx,a.asset_id""", (url, sorted(SOURCE_KINDS))).fetchall()
    result = []
    for aid, kind, name, source, mime, extra, digest, notice_id, has_view in rows:
        document = original_document_metadata((extra or {}).get("document"))
        if not has_view:
            document.pop("view_sha256", None)
        result.append({"attachment_id": aid, "notice_id": notice_id, "kind": kind, "filename": name,
                       "source_url": source, "download_url": f"/api/notice-attachments/{aid}/content",
                       "mime_type": mime, "sha256": digest, **pagination_metadata(name, document)})
        if Path(name or '').suffix.lower() in {'.xls', '.xlsx'}:
            result[-1].update(excel_query_supported=True, excel_query_tool='spreadsheets_query')
    return result


def load_attachment(asset_id, *, metadata_snapshot=False):
    with sync_pool.connection() as conn:
        row = conn.execute("""SELECT a.asset_id,a.kind,a.filename,a.source_url,a.mime_type,a.extra,
                b.data,b.sha256,b.size_bytes,a.storage_path,n.content_id,n.url,n.title
            FROM published_attachment_asset a JOIN content n USING(content_id)
            LEFT JOIN content_asset_blob b USING(asset_id)
            WHERE a.asset_id=%s AND n.content_type IN ('notice','academic') AND a.kind=ANY(%s)""",
                           (asset_id, sorted(SOURCE_KINDS))).fetchone()
        if not row:
            raise ValueError("조회 가능한 공지 첨부파일이 없습니다.")
        aid, kind, name, source, mime, extra, raw, digest, size, path, notice_id, url, title = row
        document = original_document_metadata((extra or {}).get("document"))
        if raw is None:
            binary = payload({"storage_path": path}) if path else None
            if not binary:
                raise ValueError("첨부파일의 원본 바이트가 없습니다.")
            raw, digest = binary
        else:
            raw = verify(raw, digest, size)
        view_data = None
        if document.get("view_sha256"):
            view = conn.execute("""SELECT b.data,b.sha256,b.size_bytes FROM content_asset a JOIN content_asset_blob b USING(asset_id)
                WHERE a.content_id=%s AND a.kind='attachment_rendered_pdf' AND b.sha256=%s
                AND a.extra->>'parentAttachment'=%s LIMIT 1""", (notice_id, document["view_sha256"], name)).fetchone()
            if view:
                view_data = verify(*view)
            else:
                document.pop("view_sha256", None)
    result = {"attachment_id": aid, "notice_id": notice_id, "notice_url": url, "notice_title": title,
            "filename": name, "source_url": source, "mime_type": mime, "sha256": str(digest),
            "download_url": f"/api/notice-attachments/{aid}/content", "data": bytes(raw),
            "document": document, "view_data": view_data}
    if metadata_snapshot:
        result["_document_snapshot"] = (extra or {}).get("document")
    return result


def refresh_pagination(asset_id, *, apply=False, native=False):
    """Offline, idempotent repair of old totals; source bytes/embeddings stay intact."""
    from psycopg.types.json import Jsonb
    from extractors.attachment_pages import source_document_locations
    source = load_attachment(asset_id, metadata_snapshot=True)
    before = source["_document_snapshot"]
    document = source_document_locations(source["data"], source["filename"], source["document"],
                                         view_data=source["view_data"], native=native)
    changed = document != before
    if changed and apply:
        with sync_pool.connection() as conn:
            updated = conn.execute("""UPDATE content_asset a
                SET extra=jsonb_set(COALESCE(NULLIF(a.extra,'null'::jsonb),'{}'::jsonb),'{document}',%s,true)
                WHERE a.asset_id=%s AND a.filename IS NOT DISTINCT FROM %s
                  AND COALESCE(a.extra->'document','null'::jsonb) IS NOT DISTINCT FROM %s
                  AND (NOT EXISTS (SELECT 1 FROM content_asset_blob b WHERE b.asset_id=a.asset_id)
                       OR EXISTS (SELECT 1 FROM content_asset_blob b WHERE b.asset_id=a.asset_id AND b.sha256=%s))
                RETURNING a.asset_id""", (Jsonb(document), asset_id, source["filename"], Jsonb(before),
                                          source["sha256"])).fetchone()
            if not updated:
                raise ValueError("첨부가 동시에 갱신됐습니다. 메타데이터 갱신을 다시 실행하세요.")
            # No re-embedding: only location metadata on already-bound chunks.
            fields = {k: document[k] for k in ("page_count", "slide_count", "count_status", "page_basis", "pagination_status") if k in document}
            conn.execute("""UPDATE content_chunk SET provenance=
                (COALESCE(provenance,'{}'::jsonb)-'page_count'-'slide_count'-'count_status') || %s
                WHERE source_asset_id=%s""", (Jsonb(fields), asset_id))
    return {"attachment_id": asset_id, "filename": source["filename"], "changed": changed,
            "applied": changed and apply, **pagination_metadata(source["filename"], document)}
