"""Keyword candidate selection, semantic ordering, and complete source reading."""
from __future__ import annotations

import math
from pathlib import Path

from api.chat_context import CURRENT_TURN
from api.figures import related_figures
from api.runtime_settings import load_settings
from common_tools.read_references import read_references
from config import (RERANK_CANDIDATES, SEARCH_DIVERSITY_MARGIN,
                    SEARCH_CHUNKS_PER_DOCUMENT, SEARCH_CHUNK_LIMIT, SEARCH_KEYWORD_BOOST)
from retrieval.private_ai_core import order_rows
from db.documents import search_chunks, get_stored_document
from db.hybrid_search import search_keyword_documents, search_document_text_chunks, document_chunk_counts
from db.keyword_search import normalize_keywords
from embedding.embed import embed_query
from retrieval.evidence import SCORE_FIELDS, compact_source, original_table_reference
from retrieval.evidence_budget import safe_prefix, whole_chunk_page
from retrieval.overlapping_evidence import merge_overlapping_evidence
from retrieval.rerank import rerank_scores
from adapters.knu_spreadsheets import workbook_catalog

_PREVIEW_CHARS = 800

def detail_arguments(row):
    """Expose a verified hit scope; the model can choose another valid range."""
    aid=row.get('attachment_id')
    if aid is None:
        if row.get('chunk_type') == 'body':
            return {'document_ref': f"knu:document:{row['content_id']}", 'scope': 'body'}
        return None
    source=row.get('source') or {}
    suffix=Path(row.get('attachment_name') or source.get('filename') or '').suffix.lower()
    if suffix in {'.xls','.xlsx','.ods'}:return None
    arguments={'document_ref':f"knu:document:{row['content_id']}",'file_ref':f'knu:file:{aid}'}
    slide=suffix in {'.ppt','.pptx'}
    start=source.get('slide_number') if slide else source.get('page_start')
    end=start if slide else source.get('page_end') or start
    count=source.get('slide_count' if slide else 'page_count')
    if (suffix in {'.pdf','.ppt','.pptx','.hwp','.hwpx','.doc','.docx'}
            and all(isinstance(v,int) and not isinstance(v,bool) for v in (start,end,count))
            and 1<=start<=end<=count):
        arguments.update(page_start=start,page_end=end)
    return arguments


def _with_workbooks(result, rows):
    ids = {row['attachment_id'] for row in rows if row.get('attachment_id') is not None
           and ((row.get('source') or {}).get('sheet_name')
                or Path(row.get('attachment_name') or '').suffix.lower() in {'.xls', '.xlsx'})}
    if ids:
        catalog = workbook_catalog(ids)
        if catalog:
            result['excel_workbooks'] = catalog
            result['excel_instruction'] = '검색된 행과 전체 시트 이름을 함께 확인하세요. 필요한 시트의 열·헤더는 spreadsheets_query(action=inspect, attachment_id, sheet)로 조회할 수 있습니다.'
    return result


def _vector_row(row):
    return {"content_id": row[22], "source_kind": row[12], "url": row[0], "title": row[1],
            "embedding_text": row[23] if len(row)>23 else row[2], "content": row[2], "vector_score": float(row[3]), "posted_at": row[4],
            "category": row[7], "source_name": row[11], "summary": row[14],
            "chunk_type": row[18], "attachment_name": row[19], "attachment_id": row[20],
            "source": row[21] or {}, "figures": row[17] or [],
            'chunk_kw_matches': row[24] if len(row)>30 else [],
            'title_kw_matches': row[25] if len(row)>30 else [],
            'chunk_direct_match_count': row[27] if len(row)>30 else 0,
            'title_match_count': row[28] if len(row)>30 else 0,
            'location_tier': row[29] if len(row)>30 else 0,
            'hybrid_score': float(row[30]) if len(row)>30 else float(row[3])}


def _content_scope(source):
    if source.get('content_scope'):
        return source['content_scope']
    if not source.get('table_id'):
        return 'source_chunk'
    if source.get('row_start') is None:
        return 'full_table'
    return 'full_table' if source['row_start'] == 1 and source.get('row_end') == source.get('table_row_count') else 'table_rows'


def _order(query, rows):
    if not rows:
        return [], "none", None
    try:
        scores = rerank_scores(query, [row.get("embedding_text", row["content"]) for row in rows])
        if len(scores) != len(rows) or not all(math.isfinite(float(s)) for s in scores):
            raise ValueError("Invalid reranker scores")
        for row, score in zip(rows, scores):
            row["rerank_score"] = float(score)
        ordered = order_rows("order", rows)
        if ordered is None:
            try:
                from retrieval.diversity import relevance_order
            except ModuleNotFoundError as exc:
                if exc.name != "retrieval.diversity":
                    raise
                ordered = sorted(rows, key=lambda row: -row["rerank_score"])
            else:
                ordered = relevance_order(rows)
        return ordered, 'rerank', None
    except Exception:
        # Scores from different stages are never added together. Missing vectors
        # remain visible after scored rows; their order is explicitly lexical.
        ordered = sorted(rows, key=lambda r: (r.get("vector_score") is None,
            -(r.get('hybrid_score') if r.get('hybrid_score') is not None else r.get('vector_score') or 0),
            r["content_id"]))
        method = ('hybrid' if any(r.get('vector_score') is not None and abs(r.get('hybrid_score',r['vector_score'])-r['vector_score'])>1e-12 for r in rows)
                  else 'vector' if any(r.get('vector_score') is not None for r in rows) else 'keyword')
        return ordered, method, "reranker_unavailable"


def _ranking(query, terms, *, content_type, content_id, departments,
             categories, grades, status, time_scope, year, student_levels=None, enrollment_statuses=None):
    turn = CURRENT_TURN.get()
    key = ("hybrid", query, tuple(terms), content_type, content_id,
           tuple(departments or []), tuple(categories or []), tuple(grades or []), status, time_scope, year,tuple(student_levels or []),tuple(enrollment_statuses or []))
    if turn is not None and key in turn.notice_rankings:
        return turn.notice_rankings[key]
    keyword_rows, keyword_total = [], 0
    if terms:
        keyword_rows, keyword_total = search_keyword_documents(terms, content_type=content_type,
            content_id=content_id, match_mode='any', departments=departments, categories=categories,
            grades=grades, status=status,
            **({"student_levels":student_levels,"enrollment_statuses":enrollment_statuses} if student_levels or enrollment_statuses else {}),
            time_scope=time_scope, year=year, offset=0, limit=None)
    fallback = bool(terms and keyword_total == 0)
    meta = {"search_method": "keyword_semantic" if keyword_rows else "semantic",
            "semantic_fallback": fallback, "fallback_reason": "no_keyword_matches" if fallback else None,
            "keyword_total": keyword_total, "candidate_pool_limit": RERANK_CANDIDATES,
            'keyword_document_limit': None, 'keyword_boost_max': SEARCH_KEYWORD_BOOST if keyword_rows else 0,
            "warnings": []}
    vector_rows = []
    try:
        embedding = load_settings()["embedding"]
        vector = embed_query(query, embedding)
        vector_rows = search_chunks(vector, departments=departments, categories=categories,
            grades=grades, status=status, embedding_settings=embedding,
            **({"student_levels":student_levels,"enrollment_statuses":enrollment_statuses} if student_levels or enrollment_statuses else {}),
            content_type=None if content_type == "all" else content_type, time_scope=time_scope, year=year,
            content_ids=[content_id] if content_id else [r["content_id"] for r in keyword_rows] or None,
            distinct_by_doc=False, latest_only=True, limit=None if content_id else RERANK_CANDIDATES,
            **({'keywords':terms, 'keyword_boost': SEARCH_KEYWORD_BOOST} if keyword_rows else {}))
    except Exception:
        if not keyword_rows:
            raise
        meta["warnings"].append("embedding_search_unavailable")
    rows = [_vector_row(row) for row in vector_rows]
    keywords_by_id = {row["content_id"]: row for row in keyword_rows}
    for row in rows:
        selected = keywords_by_id.get(row["content_id"], {})
        row.update(keyword_score=selected.get("keyword_score", 0),
                   doc_keyword_match_count=selected.get('doc_keyword_match_count',0),
                   keyword_fields=selected.get("keyword_fields", []),
                   keyword_excerpt=selected.get("matched_excerpt"))
    if content_id is not None and keyword_rows:
        # Do not lose stored tables/figures when the active embedding dataset is
        # incomplete or changed. Source text is read as-is, without re-embedding.
        document = get_stored_document(content_id, content_type=content_type)
        available = {row["content"] for row in rows}
        for chunk in search_document_text_chunks(content_id):
            if chunk["content"] not in available:
                rows.append({**chunk, "content_id": content_id, "source_kind": document["source_kind"],
                    "title": document["title"], "url": document["url"], "vector_score": None,
                    "keyword_score": keyword_rows[0]["keyword_score"], "figures": document["figures"]})
    elif content_id is None:
        found = {row["content_id"] for row in rows}
        for candidate in keyword_rows:
            if len(rows) >= RERANK_CANDIDATES:
                break
            if candidate["content_id"] not in found:
                rows.append({**candidate, "content": candidate["matched_excerpt"] or candidate["title"],
                    "vector_score": None, "source": {}, "attachment_id": None,
                    "attachment_name": None, "chunk_type": None, "figures": [],
                    "keyword_excerpt": candidate["matched_excerpt"]})
        if any(row.get("vector_score") is None for row in rows):
            meta["warnings"].append("keyword_candidates_without_current_vectors")
    if content_id is None and len(rows) > RERANK_CANDIDATES:
        rows = rows[:RERANK_CANDIDATES]
        meta['warnings'].append('candidate_pool_capped')
    ranked, method, warning = _order(query, rows)
    meta["ranking_method"] = method
    if warning:
        meta["warnings"].append(warning)
    result = ranked, meta
    if turn is not None:
        turn.notice_rankings[key] = result
    return result


def search_documents(query=None, keywords=None, *, content_type="all", content_id=None,
                     departments=None, categories=None, grades=None, status="any", time_scope="current",
                     year=None, offset=0, limit=5, max_chars=6000,
                     chunks_per_document=SEARCH_CHUNKS_PER_DOCUMENT, chunk_limit=SEARCH_CHUNK_LIMIT,
                     table_id=None, row_start=None, row_end=None, student_levels=None, enrollment_statuses=None):
    if content_type not in {"notice", "academic", "all"}:
        raise ValueError("잘못된 content_type입니다.")
    terms = normalize_keywords(keywords) if keywords else []
    document = get_stored_document(content_id, content_type=content_type) if content_id else None
    if content_id and document is None:
        return {"status": "not_found", "content_id": content_id, "evidence_chunks": [], "next_offset": None}
    if table_id is not None:
        if document is None:
            raise ValueError('표 행 조회에는 문서 ID가 필요합니다.')
        from db.hybrid_search import read_table_rows
        chunk = read_table_rows(content_id, table_id, row_start or 1, row_end, max_chars=max_chars)
        if chunk:
            chunk['source'] = compact_source(chunk['source'])
        oversized = bool(chunk and chunk.get('status') == 'row_exceeds_budget')
        selected = [chunk] if chunk and not oversized else []
        return {'status':'row_exceeds_budget' if oversized else 'ok' if selected else 'not_found',
                'content_id':content_id, 'title':document['title'], 'url':document['url'],
                'evidence_chunks':selected, 'omitted_chunks':[chunk] if oversized else [],
                'next_row_start':chunk.get('next_row_start') if chunk else None,
                'has_more':bool(chunk and chunk.get('next_row_start') is not None),
                'content_scope':chunk.get('content_scope') if chunk else None,
                'table_id':table_id, 'table_row_count':chunk['source'].get('table_row_count') if chunk else None,
                'requested_row_end':chunk.get('requested_row_end') if chunk else row_end,
                'text_budget':max_chars,'text_chars':chunk.get('text_chars',0) if chunk else 0,
                'retrieval_method':'table_rows', 'attachments':document['attachments']}
    query = (query or '').strip()
    if not query:
        raise ValueError("의미 검색용 질문이 필요합니다.")
    ranked, meta = _ranking(query, terms, content_type=content_type, content_id=content_id,
        departments=departments, categories=categories, grades=grades, status=status, time_scope=time_scope,
        student_levels=student_levels,enrollment_statuses=enrollment_statuses,
        year=year)
    if meta['ranking_method'] == 'rerank':
        merge_budget = max_chars if document is not None else min(max_chars, _PREVIEW_CHARS)
        ranked = merge_overlapping_evidence(ranked, merge_budget)
    base = {**meta, "query": query, "keywords": terms, "content_type": content_type,
            'keyword_match': 'any', "offset": offset, "text_budget": max_chars}
    if document is not None:
        chunks = []
        for rank, row in enumerate(ranked):
            name = row["attachment_name"]
            figures = [f for f in document["figures"] if not name or not f.get("parent_attachment")
                       or name.startswith(f["parent_attachment"])]
            hint = detail_arguments(row)
            chunks.append({"content_id": content_id, "source_kind": document["source_kind"],
                "url": row["url"], "title": row["title"], "content": row["content"],
                "rank_offset": rank, "chunk_type": row["chunk_type"],
                "attachment_id": row["attachment_id"], "attachment_name": name,
                "source": compact_source(row["source"]), "content_scope":_content_scope(row["source"]), "related_images": related_figures(figures, row["content"]),
                **{k: row.get(k) for k in SCORE_FIELDS},
                **original_table_reference(content_id, row['source']),
                **(read_references(hint, row['source']) if hint else {})})
        selected, oversized, next_offset = whole_chunk_page(chunks, offset, limit, max_chars)
        return _with_workbooks({**base, "status": "ok" if selected else "chunk_exceeds_budget" if oversized else "no_results",
                "content_id": content_id, "title": document["title"], "url": document["url"],
                "source_kind": document["source_kind"], **document_chunk_counts(content_id),
                "ranked_segment_count":len(chunks),
                "evidence_chunks": selected, "omitted_chunks": oversized, "next_offset": next_offset,
                "has_more": next_offset is not None, "attachments": document["attachments"],
                "text_chars": sum(len(row["content"]) for row in selected)}, selected)
    if meta['ranking_method'] == 'rerank':
        options = dict(margin=SEARCH_DIVERSITY_MARGIN, document_target=limit,
                       per_document_target=chunks_per_document)
        ordered = order_rows("diversify", ranked, **options)
        if ordered is not None:
            ranked = ordered
        else:
            try:
                from retrieval.diversity import diversify
            except ModuleNotFoundError as exc:
                if exc.name != "retrieval.diversity":
                    raise
            else:
                ranked = diversify(ranked, score_key="rerank_score", **options)
    candidates, by_id, selected_rows, remaining, position = [], {}, [], max_chars, offset
    while position < len(ranked) and len(selected_rows) < chunk_limit:
        row = ranked[position]
        first = row['content_id'] not in by_id
        title = str(row['title'] or '') if first else ''
        if len(title) > remaining:
            break
        available = remaining - len(title)
        summary = safe_prefix(row['summary'] or '', min(500, available)) if first else ''
        available -= len(summary)
        preview = safe_prefix(row['content'], min(_PREVIEW_CHARS, available))
        # Do not consume a row solely because the page's remaining budget is low.
        if not preview and row['content'] and available < min(_PREVIEW_CHARS, len(row['content'])):
            break
        available -= len(preview)
        excerpt = safe_prefix(str(row.get('keyword_excerpt') or ''), min(270, available)) if first else ''
        remaining -= len(title) + len(summary) + len(preview) + len(excerpt)
        matched = {'matched_chunk': preview or None, 'preview_only': True,
            'preview_chars': len(preview), 'source_chars': len(row['content']),
            'attachment_id': row['attachment_id'], 'attachment_name': row['attachment_name'],
            'source': compact_source(row['source']), 'content_scope': _content_scope(row['source']),
            **{k: row.get(k) for k in SCORE_FIELDS}}
        hint=detail_arguments(row)
        if hint:matched['detail_arguments']=hint
        if first:
            candidate = {'content_id': row['content_id'], 'source_kind': row['source_kind'],
                'url': row['url'], 'title': title, 'summary': summary, 'category': row['category'],
                'source_name': row['source_name'], 'posted_at': str(row['posted_at']) if row['posted_at'] else None,
                'keyword_excerpt': excerpt or None, 'preview_only': True,
                'attachment_id': row['attachment_id'], 'attachment_name': row['attachment_name'],
                'source': compact_source(row['source']), 'content_scope': _content_scope(row['source']),
                **{k: row.get(k) for k in (*SCORE_FIELDS, 'keyword_fields')},
                'matched_chunks': []}
            candidates.append(candidate); by_id[row['content_id']] = candidate
        if first and hint:candidate['detail_arguments']=hint
        by_id[row['content_id']]['matched_chunks'].append(matched)
        selected_rows.append(row); position += 1
    next_offset = position if position < len(ranked) else None
    return _with_workbooks({**base, "status": "ok" if candidates else "no_results", "candidates": candidates,
            "total_candidates": len({r['content_id'] for r in ranked}), 'ranked_chunk_count': len(ranked),
            'returned_chunk_count': len(selected_rows), 'text_chars': max_chars - remaining,
            'selection': {'document_target': limit, 'chunks_per_document_target': chunks_per_document,
                'chunk_limit': chunk_limit, 'score_margin': SEARCH_DIVERSITY_MARGIN if meta['ranking_method']=='rerank' else None,
                'method': 'score_band_diversity' if meta['ranking_method']=='rerank' else 'relevance_only'},
            "next_offset": next_offset,
            "next_action": "documents_read" if candidates else None}, selected_rows)
