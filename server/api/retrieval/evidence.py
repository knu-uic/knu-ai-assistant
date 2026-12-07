"""Compact source metadata shared by document retrieval and attachment views."""
from __future__ import annotations

import re

from common_tools.read_references import read_references

SCORE_FIELDS = (
    'keyword_score', 'chunk_kw_matches', 'title_kw_matches', 'chunk_direct_match_count',
    'location_tier', 'title_match_count', 'doc_keyword_match_count', 'hybrid_score',
    'vector_score', 'rerank_score',
)
_SEARCH_DIAGNOSTICS = {
    'candidate_pool_limit', 'keyword_document_limit', 'keyword_boost_max', 'ranked_chunk_count',
    'selection', 'text_budget', 'text_chars', 'returned_chunk_count',
}
_PREVIEW_DIAGNOSTICS = {*SCORE_FIELDS, 'keyword_fields'}


def compact_source(source: dict) -> dict:
    """The answer model needs file/page locations, not every parser offset."""
    keys = {"asset_id", "filename", "page_start", "page_end", "slide_number", "sheet_name",
            "cell_range", "source_url", "download_url", "page_basis", "pagination_status",
            "page_count", "slide_count", "count_status", "table_id", "row", "row_start", "row_end",
            "table_row_count", "row_basis", "context_rows", "parent_chunk_id", "parent_chunk_ids",
            "embedding_status", "header_basis", "content_scope",
            "parent_table_id", "row_lookup_supported", "search_unit", "block_id",
            "page_lookup_supported", "page_image_supported"}
    return {key: value for key, value in source.items() if key in keys and value is not None}


def original_table_reference(content_id, source):
    table_id = source.get('table_id')
    if type(content_id) is int and isinstance(table_id, str) and re.fullmatch(
            r'[0-9a-f]{20}-[1-9][0-9]*(?:\.[1-9][0-9]*)*', table_id):
        return {'original_table_ref': f'knu:table:{content_id}/{table_id}'}
    return {}


def model_search_result(result: dict) -> dict:
    """Prepare search previews and share repeated metadata by exact file reference."""
    rows_by_file = {}

    def copy_preview(row, content_id):
        preview = {key: value for key, value in row.items() if key not in _PREVIEW_DIAGNOSTICS}
        preview.update(original_table_reference(content_id, row.get('source') or {}))
        if row.get('detail_arguments'):
            preview.update(read_references(row['detail_arguments'], row.get('source') or {}))
        if preview.get('source_ref'):
            preview.pop('detail_arguments', None)
        file_ref = preview.get('file_ref')
        if file_ref:
            if isinstance(preview.get('source'), dict):
                preview['source'] = dict(preview['source'])
            rows_by_file.setdefault(file_ref, []).append(preview)
        return preview

    visible = {key: value for key, value in result.items() if key not in _SEARCH_DIAGNOSTICS}
    if visible.get('next_action') == 'documents_read':
        visible.pop('next_action')
    visible['candidates'] = candidates = []
    for row in result['candidates']:
        candidate = {key: value for key, value in row.items()
                     if key not in _PREVIEW_DIAGNOSTICS | {
                         'detail_arguments', 'attachment_id', 'attachment_name', 'file_ref',
                         'source', 'content_scope',
                     }}
        if isinstance(row.get('matched_chunks'), list):
            candidate['matched_chunks'] = [copy_preview(hit, row.get('content_id')) for hit in row['matched_chunks']]
        candidates.append(candidate)

    attachments = {}
    for file_ref, rows in rows_by_file.items():
        shared = {}
        for field in ('filename', 'source_url', 'download_url'):
            locations = []
            for row in rows:
                source = row.get('source') or {}
                if isinstance(source.get(field), str) and source[field]:
                    locations.append((source, field))
                if field == 'filename' and isinstance(row.get('attachment_name'), str) and row['attachment_name']:
                    locations.append((row, 'attachment_name'))
            values = {entry[key] for entry, key in locations}
            if len(locations) > 1 and len(values) == 1:
                shared[field] = values.pop()
                for entry, key in locations:
                    del entry[key]
        if shared:
            attachments[file_ref] = shared
    if attachments:
        visible['attachments_by_file_ref'] = attachments
    return visible
