"""Source-aware keyword candidate selection for notices and academic guides."""
from __future__ import annotations

from psycopg.rows import dict_row

from db.pool import sync_pool
from db.keyword_search import _parameters, _content_filters, _match, _excerpt, SOURCE_TEXT
from notice_deadlines import NOTICE_PERIOD_JOIN_SQL

SEARCH_TEXT = f"CASE WHEN nc.provenance ? 'parent_chunk_id' THEN nc.embedding_text ELSE {SOURCE_TEXT} END"


def search_keyword_documents(keywords, *, content_type="all", match_mode="all", department=None,
                             category=None, time_scope="current", year=None,
                             content_id=None, offset=0, limit=50,
                             departments=None, categories=None, grades=None, status="any", student_levels=None, enrollment_statuses=None):
    terms, params = _parameters(keywords, match_mode)
    conditions = _content_filters(params, content_type=content_type, department=department,
                                 category=category, time_scope=time_scope, year=year,
                                 departments=departments, categories=categories, grades=grades, status=status, student_levels=student_levels, enrollment_statuses=enrollment_statuses)
    if content_id is not None:
        conditions.append("n.content_id=%(content_id)s")
        params["content_id"] = content_id
    params.update(offset=offset, limit=limit)
    scores, fields, matches = [], [], []
    for i, term in enumerate(terms):
        title = _match("n.title", i, term)
        body = _match("n.body_content", i, term)
        attachment = f"""EXISTS (SELECT 1 FROM content_asset a WHERE a.content_id=n.content_id
            AND a.kind LIKE 'attachment_%%' AND {_match('a.extracted_text', i, term)})
            OR EXISTS (SELECT 1 FROM content_chunk_search_view nc WHERE nc.content_id=n.content_id
                AND nc.chunk_type='attachment' AND {_match(SEARCH_TEXT, i, term)}
                AND nc.embedding_dataset_id=(SELECT c.embedding_dataset_id FROM content_chunk c
                    WHERE c.content_id=n.content_id ORDER BY c.created_at DESC,c.chunk_id DESC LIMIT 1))"""
        # Unlocated legacy text remains searchable but gets no fabricated file/page.
        combined = _match("n.content", i, term)
        matches.append(f"({title} OR {body} OR {attachment} OR {combined})")
        scores.append(f"CASE WHEN {title} THEN 3 WHEN {body} THEN 2 WHEN ({attachment}) OR {combined} THEN 1 ELSE 0 END")
        fields.append(f"CASE WHEN {title} THEN 'title' WHEN {body} THEN 'body' WHEN ({attachment}) THEN 'attachment' WHEN {combined} THEN 'stored_content' ELSE NULL END")
    conditions.append("(" + (" AND " if match_mode == "all" else " OR ").join(matches) + ")")
    joins = "FROM published_content n JOIN source s USING(source_id) JOIN category cat USING(category_id)"
    if status != "any":
        joins += "\n" + NOTICE_PERIOD_JOIN_SQL
    where = " AND ".join(conditions)
    asset_match = " OR ".join(_match('a.extracted_text', i, term) for i, term in enumerate(terms))
    chunk_match = " OR ".join(_match(SEARCH_TEXT, i, term) for i, term in enumerate(terms))
    asset_excerpt = f"""(SELECT {_excerpt('a.extracted_text', terms)} FROM content_asset a
        WHERE a.content_id=n.content_id AND a.kind LIKE 'attachment_%%' AND ({asset_match})
        ORDER BY a.order_idx,a.asset_id LIMIT 1)"""
    chunk_excerpt = f"""(SELECT {_excerpt(SEARCH_TEXT, terms)} FROM content_chunk_search_view nc
        WHERE nc.content_id=n.content_id AND ({chunk_match})
          AND nc.embedding_dataset_id=(SELECT c.embedding_dataset_id FROM content_chunk c
            WHERE c.content_id=n.content_id ORDER BY c.created_at DESC,c.chunk_id DESC LIMIT 1)
        ORDER BY nc.chunk_idx,nc.chunk_id LIMIT 1)"""
    query = f"""SELECT n.content_id,n.content_type AS source_kind,n.url,n.title,n.summary,
        cat.name AS category,s.name AS source_name,n.posted_at,
        ({' + '.join(scores)}) AS keyword_score,
        ARRAY[{','.join(fields)}] AS keyword_fields,
        ({' + '.join(f'CASE WHEN ({m}) THEN 1 ELSE 0 END' for m in matches)}) AS doc_keyword_match_count,
        COALESCE({_excerpt('n.content', terms)},{_excerpt('n.body_content', terms)},
                 {asset_excerpt},{chunk_excerpt},{_excerpt('n.title', terms)}) AS matched_excerpt,
        count(*) OVER() AS total
        {joins} WHERE {where}
        ORDER BY keyword_score DESC,n.posted_at DESC NULLS LAST,n.content_id
        OFFSET %(offset)s LIMIT %(limit)s"""
    with sync_pool.connection() as conn:
        with conn.cursor(row_factory=dict_row) as cursor:
            rows = cursor.execute(query, params).fetchall()
            total = int(rows[0]["total"]) if rows else int(cursor.execute(
                f"SELECT count(*) AS total {joins} WHERE {where}", params).fetchone()["total"]) if offset else 0
    return rows, total


def search_document_text_chunks(content_id):
    """Read current source chunks even when their embeddings are from another model."""
    with sync_pool.connection() as conn:
        with conn.cursor(row_factory=dict_row) as cursor:
            return cursor.execute(f"""SELECT nc.content,nc.chunk_idx,nc.chunk_type,nc.attachment_name,
                nc.source_asset_id AS attachment_id,nc.provenance AS source,nc.embedding_text,
                {SOURCE_TEXT} AS source_text
                FROM content_chunk_search_view nc WHERE nc.content_id=%s
                  AND nc.embedding_dataset_id=(SELECT c.embedding_dataset_id FROM content_chunk c
                    WHERE c.content_id=nc.content_id ORDER BY c.created_at DESC,c.chunk_id DESC LIMIT 1)
                ORDER BY nc.chunk_idx,nc.chunk_id""", (content_id,)).fetchall()


def read_table_rows(content_id, table_id, row_start, row_end=None, *, max_chars=None):
    from embedding.search_inputs import read_rows
    with sync_pool.connection() as conn:
        with conn.cursor(row_factory=dict_row) as cur:
            row = cur.execute("""SELECT p.content,p.attachment_name,p.provenance,p.source_asset_id,
                n.title,n.url,n.content_type,p.chunk_id FROM content_chunk p JOIN published_content n USING(content_id)
                WHERE p.content_id=%s AND EXISTS (SELECT 1 FROM content_chunk_search s
                    WHERE s.parent_chunk_id=p.chunk_id AND s.provenance->>'table_id'=%s)
                ORDER BY p.created_at DESC,p.chunk_id DESC LIMIT 1""",(content_id,table_id)).fetchone()
    if row is None:
        return None
    part = read_rows(row['content'], table_id, row_start, row_end, row['attachment_name'], max_chars=max_chars)
    if part is None:
        return None
    return {'content_id':content_id,'title':row['title'],'url':row['url'],
            'source_kind':row['content_type'],'content':part['content'],
            'attachment_id':row['source_asset_id'],'attachment_name':row['attachment_name'],
            'source':{**row['provenance'],**part['source'],'parent_chunk_id':row['chunk_id']},
            'chunk_type':'table_rows', 'content_scope':part['source']['content_scope'],
            **{k:part[k] for k in ('next_row_start','requested_row_end','text_chars','required_chars','status') if k in part}}


def document_chunk_counts(content_id):
    """Source objects and their search representations are different counts."""
    with sync_pool.connection() as conn:
        row = conn.execute("""WITH current_chunks AS (
            SELECT p.chunk_id FROM content_chunk p WHERE p.content_id=%s
              AND p.embedding_dataset_id=(SELECT c.embedding_dataset_id FROM content_chunk c
                WHERE c.content_id=%s ORDER BY c.created_at DESC,c.chunk_id DESC LIMIT 1))
            SELECT count(*),COALESCE(sum(GREATEST(1,(SELECT count(*) FROM content_chunk_search s WHERE s.parent_chunk_id=p.chunk_id))),0)
            FROM current_chunks p""",(content_id,content_id)).fetchone()
    return {'source_chunk_count':int(row[0]), 'search_segment_count':int(row[1])}
