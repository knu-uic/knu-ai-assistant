"""입학연도 조건으로 교과과정 페이지를 확정하고 선택적으로 관련 순서로 읽는다."""
import re

from psycopg.rows import dict_row

from db.pool import sync_pool
from parsers.table_representations import page_view, table_summaries


def get_curriculum_pages(department, admission_year, *, offset=0, limit=2, max_chars=24000,
                         representation='source', admission_type='freshman', query=None):
    if not department or type(admission_year) is not int or not 1900 <= admission_year <= 2200:
        raise ValueError('학과와 입학연도를 지정하세요.')
    if admission_type not in {'freshman', 'transfer'}: raise ValueError('입학 유형이 잘못됐습니다.')
    departments = ['소프트웨어학과', '소프트웨어공학과'] if department in {'소프트웨어학과','소프트웨어공학과'} else [department]
    matching_sql = """WITH eligible AS (
        SELECT n.content_id,n.title,n.content,n.extra,n.source_id,
            CASE WHEN jsonb_typeof(n.extra->'curriculum'->'admission_year_start')='number'
                 THEN (n.extra->'curriculum'->>'admission_year_start')::int END AS intake_start,
            CASE WHEN jsonb_typeof(n.extra->'curriculum'->'admission_year_end')='number'
                 THEN (n.extra->'curriculum'->>'admission_year_end')::int END AS intake_end,
            CASE WHEN n.extra->>'source_sha256' ~ '^[0-9a-f]{64}$'
                       AND n.extra->'curriculum'->>'page_number' ~ '^[1-9][0-9]*$'
                 THEN (n.extra->>'source_sha256')||':'||(n.extra->'curriculum'->>'page_number')
                 ELSE 'content:'||n.content_id::text END AS original_page_key
        FROM content n JOIN source s USING(source_id)
        WHERE n.content_type='academic' AND n.archived_at IS NULL
          AND s.department=ANY(%s) AND n.extra->>'retrieval_mode'='curriculum_sql'
          AND COALESCE(n.extra->'curriculum'->>'admission_type','freshman')=%s
    ), matched_raw AS (
        SELECT * FROM eligible WHERE intake_start <= %s AND (intake_end IS NULL OR intake_end >= %s)
          AND COALESCE(extra->'curriculum'->>'range_status','resolved') NOT IN ('conflict','unknown')
          AND NOT EXISTS (SELECT 1 FROM jsonb_array_elements(CASE WHEN jsonb_typeof(extra->'curriculum'->'range_conflicts')='array'
            THEN extra->'curriculum'->'range_conflicts' ELSE '[]'::jsonb END) issue
            WHERE (issue->>'start')::int <= %s AND (issue->>'end' IS NULL OR (issue->>'end')::int >= %s))
    ), matched AS (
        -- Collapse only identical copies with verified original-page provenance.
        -- Different text, intake ranges, pages, or unknown provenance survive.
        SELECT DISTINCT ON (original_page_key,intake_start,intake_end,content) *
        FROM matched_raw
        ORDER BY original_page_key,intake_start,intake_end,content,content_id DESC
    ) """
    params = [departments, admission_type, admission_year, admission_year, admission_year, admission_year]
    relevance = ''
    rank_params = []
    if query:
        terms = re.findall(r'[a-z0-9가-힣]{2,}', query.lower())
        compact_query = ''.join(terms)
        if compact_query:
            aliases = {
                '전공필수': ('전공필수', '전필'),
                '전공선택': ('전공선택', '전선'),
                '교양필수': ('교양필수', '교필'),
            }
            for alternatives in aliases.values():
                if alternatives[0] in compact_query or alternatives[1] in terms:
                    terms.extend(alternatives)
            rank_params = [list(dict.fromkeys([compact_query, *terms]))]
            relevance = """(SELECT COALESCE(SUM(length(term)), 0) FROM unnest(%s::text[]) AS terms(term)
                WHERE strpos(regexp_replace(lower(regexp_replace(concat_ws(' ', m.title, m.content),
                    '<[^>]*>', ' ', 'g')), '[^a-z0-9가-힣]', '', 'g'), term) > 0) DESC, """
    with sync_pool.connection() as conn:
        total = conn.execute(matching_sql + 'SELECT count(*) FROM matched', params).fetchone()[0]
        review = conn.execute(matching_sql + """SELECT content_id,title,extra->'curriculum'->>'year_label' FROM eligible
            WHERE (intake_start IS NULL OR (intake_start<=%s AND (intake_end IS NULL OR intake_end>=%s)))
              AND (COALESCE(extra->'curriculum'->>'range_status','resolved') IN ('conflict','unknown')
                   OR EXISTS (SELECT 1 FROM jsonb_array_elements(CASE WHEN jsonb_typeof(extra->'curriculum'->'range_conflicts')='array'
                     THEN extra->'curriculum'->'range_conflicts' ELSE '[]'::jsonb END) issue
                     WHERE (issue->>'start')::int <= %s AND (issue->>'end' IS NULL OR (issue->>'end')::int >= %s)))
            ORDER BY content_id LIMIT 10""", [*params, admission_year, admission_year, admission_year, admission_year]).fetchall()
        with conn.cursor(row_factory=dict_row) as cursor:
            rows = cursor.execute(matching_sql + """SELECT m.*, a.asset_id, a.filename FROM matched m
                LEFT JOIN LATERAL (
                    SELECT a.asset_id,a.filename FROM content_asset a
                    JOIN content_asset_blob b USING(asset_id) JOIN content owner ON owner.content_id=a.content_id
                    WHERE a.kind='attachment_pdf' AND owner.source_id=m.source_id
                      AND a.source_url=m.extra->>'source_pdf_url' AND b.sha256=m.extra->>'source_sha256'
                    ORDER BY a.asset_id LIMIT 1
                ) a ON true
                ORDER BY """ + relevance + """m.extra->>'source_pdf_url',
                    (m.extra->'curriculum'->>'page_number')::int, m.content_id
                OFFSET %s LIMIT %s""", [*params, *rank_params, offset, limit]).fetchall()
    pages, used, omitted = [], 0, None
    for row in rows:
        item = row['extra']['curriculum']
        text = page_view(item, row['content'], representation)
        length = len(text)
        if used + length > max_chars:
            if not pages:
                omitted = {'content_id': row['content_id'], 'offset': offset, 'required_chars': length}
            break
        aid = row['asset_id']
        pages.append({'content_id': row['content_id'], 'title': row['title'], 'content': text,
            'source_ref': f"knu:read:{row['content_id']}/body",
            'source_sha256':row['extra'].get('source_sha256'),
            'representation': representation, 'tables': table_summaries(item.get('table_representations') or []),
            'admission_type': admission_type, 'range_status': item.get('range_status','resolved'),
            'range_source': item.get('range_source'), 'range_end_evidence': item.get('range_end_evidence',[]),
            'page_number': item['page_number'], 'page_count': row['extra'].get('page_count'),
            'year_label': item['year_label'], 'admission_year_start': row['intake_start'],
            'admission_year_end': row['intake_end'], 'range_basis': item['range_basis'],
            'attachment_id': aid, 'filename': row['filename'],
            'source_url': row['extra']['source_pdf_url'],
            'download_url': f'/api/notice-attachments/{aid}/content' if aid else None,
            'page_image_url': f"/api/notice-attachments/{aid}/pages/{item['page_number']}/image" if aid else None,
            'page_lookup_supported': bool(aid and row['extra'].get('page_count'))})
        used += length
    following = offset + len(pages)
    result = {'status': 'page_exceeds_budget' if omitted else 'partial_with_review' if pages and review else 'ok' if pages else 'requires_review' if review else 'not_found',
            'representation': representation,
            'admission_type': admission_type,
            'review_candidates': [{'content_id': row[0], 'title':row[1], 'year_label':row[2]} for row in review],
            'department': department, 'admission_year': admission_year, 'total': int(total),
            'offset': offset, 'returned': len(pages), 'next_offset': following if pages and following < total else None,
            'pages': pages, 'text_chars': used, 'max_chars': max_chars, 'omitted_page': omitted}
    if review: result['message'] = '표시 연도 미확인 또는 적용 범위가 충돌하는 자료가 있습니다. 원문 확인 없이 교육과정을 확정하지 마세요.'
    return result
