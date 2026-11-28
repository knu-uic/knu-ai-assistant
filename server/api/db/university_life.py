"""Student browsing of stored university-life documents, separate from notices."""
from psycopg.rows import dict_row

from db.pool import sync_pool


def list_documents(source_codes, department=None):
    with sync_pool.connection() as conn, conn.cursor(row_factory=dict_row) as cursor:
        return cursor.execute("""SELECT n.content_id, n.title, n.url, s.code AS source_code,
            n.extra->'curriculum'->>'year_label' AS year_label,
            n.extra->'curriculum'->'admission_year_start' AS admission_year_start,
            n.extra->'curriculum'->'admission_year_end' AS admission_year_end,
            n.extra->'curriculum'->>'range_status' AS range_status,
            n.extra->>'source_pdf_url' AS original_url
            FROM published_content n JOIN source s USING(source_id)
            WHERE n.content_type='academic' AND n.archived_at IS NULL
              AND s.code=ANY(%s) AND (%s::text IS NULL OR s.department=%s)
            ORDER BY s.name, n.extra->'curriculum'->>'admission_year_start' DESC NULLS LAST,
                n.title DESC, n.content_id DESC""", (source_codes, department, department)).fetchall()


def read_document(content_id, source_codes):
    from crawlers.registry import academic_sources
    curriculum_codes = {source["code"] for source in academic_sources("curriculum")}
    with sync_pool.connection() as conn, conn.cursor(row_factory=dict_row) as cursor:
        row = cursor.execute("""SELECT n.content_id,n.title,n.url,n.source_id,n.extra,s.code
            FROM published_content n JOIN source s USING(source_id) WHERE n.content_id=%s
            AND n.content_type='academic' AND n.archived_at IS NULL AND s.code=ANY(%s)""",
            (content_id, source_codes)).fetchone()
        if row is None:
            return None
        extra = row["extra"] or {}
        result = {"content_id": row["content_id"], "title": row["title"], "url": row["url"],
                  "original_url": extra.get("source_pdf_url") or row["url"],
                  "document_type": "curriculum" if row["code"] in curriculum_codes else "guide"}
        if result["document_type"] == "curriculum":
            page = (extra.get("curriculum") or {}).get("page_number")
            original = cursor.execute("""SELECT a.asset_id FROM content_asset a
                JOIN content_asset_blob b USING(asset_id)
                JOIN published_content owner ON owner.content_id=a.content_id
                WHERE owner.source_id=%s AND a.kind='attachment_pdf'
                AND a.source_url=%s AND b.sha256=%s ORDER BY a.asset_id LIMIT 1""",
                (row["source_id"], extra.get("source_pdf_url"), extra.get("source_sha256"))).fetchone()
            # The URL and digest must match the ingested PDF. Never fetch today's
            # school PDF and assume that its page numbers still refer to this year.
            image = (f"/api/notice-attachments/{original['asset_id']}/pages/{page}/image"
                     if original and type(page) is int and page > 0 else None)
            return {**result, "page_image_url": image, "html": "", "text": "", "attachments": []}
    from db.documents import get_stored_document
    from office_engine.blocks import build, render
    document = get_stored_document(content_id=content_id, content_type="academic")
    if document is None:
        return None
    return {**result, "html": render(build(document["blocks"])),
            "text": document["content"], "attachments": document["attachments"]}
