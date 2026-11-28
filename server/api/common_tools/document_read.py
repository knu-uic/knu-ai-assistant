"""Read complete source blocks within an explicit document/attachment/page scope."""
from __future__ import annotations

from contextvars import ContextVar
import hashlib
import json
from pathlib import Path
from typing import Awaitable, Callable

READ_RESULT_FITS: ContextVar[Callable[[dict], Awaitable[bool]] | None] = ContextVar(
    'document_read_result_fits', default=None)


def _estimated_tokens(value: dict) -> int:
    text = json.dumps(value, ensure_ascii=False, default=str)
    ascii_count = sum(ord(c) <= 127 for c in text)
    return int(ascii_count / 4 + (len(text) - ascii_count) / 1.5 + 1)


def _scope(document, attachment_id, page_start, page_end, *, body_only=False):
    """Select stored evidence only; never substitute another attachment/page."""
    scope = {'kind': 'document', 'content_id': document['content_id']}
    if attachment_id is None:
        if page_start is not None or page_end is not None:
            return [], scope, ('invalid_scope', 'attachment_id_required')
        if body_only:
            blocks = [block for block in document['blocks'] if block.get('attachment_id') is None]
            return blocks, {**scope, 'kind': 'document_body'}, None
        return document['blocks'], scope, None
    scope.update(kind='attachment', attachment_id=attachment_id)
    attachment = next((a for a in document.get('attachments', []) if a['attachment_id'] == attachment_id), None)
    if attachment is None:
        return [], scope, ('invalid_scope', 'attachment_not_in_document')
    scope.update(filename=attachment.get('filename'), page_basis=attachment.get('page_basis'))
    blocks = [b for b in document['blocks'] if b.get('attachment_id') == attachment_id]
    if page_start is None and page_end is None:
        if not blocks:
            return [], scope, ('unavailable', 'stored_blocks_unavailable')
        return blocks, scope, None
    if page_start is None:
        return [], scope, ('invalid_scope', 'page_start_required')
    end = page_start if page_end is None else page_end
    scope.update(kind='attachment_pages', page_start=page_start, page_end=end)
    if any(isinstance(v, bool) or not isinstance(v, int) or v < 1 for v in (page_start, end)) or end < page_start:
        return [], scope, ('invalid_range', 'invalid_page_range')
    suffix = Path(attachment.get('filename') or '').suffix.lower()
    if suffix in {'.xls', '.xlsx', '.ods'}:
        return [], scope, ('unsupported_scope', 'use_spreadsheets_query_for_sheets_rows_and_aggregates')
    slide = suffix in {'.ppt', '.pptx'}
    if suffix not in {'.pdf', '.ppt', '.pptx', '.doc', '.docx', '.hwp', '.hwpx'}:
        return [], scope, ('unsupported_scope', 'attachment_has_no_document_pages')
    count = attachment.get('slide_count' if slide else 'page_count')
    scope.update(location_type='slide' if slide else 'page', page_count=count)
    if not isinstance(count, int) or count < 1:
        return [], scope, ('unavailable', 'total_page_count_unknown')
    if end > count:
        return [], scope, ('invalid_range', 'page_range_out_of_bounds')
    if not blocks:
        return [], scope, ('unavailable', 'stored_blocks_unavailable')
    if any((b.get('slide_number') if slide else b.get('page_start')) is None for b in blocks):
        return [], scope, ('unavailable', 'stored_block_page_locations_unavailable')
    selected = [b for b in blocks if page_start <= (b.get('slide_number') if slide else b.get('page_end') or b['page_start'])
                and (b['slide_number'] if slide else b['page_start']) <= end]
    if not selected:
        return [], scope, ('unavailable', 'no_stored_blocks_in_requested_pages')
    return selected, scope, None


async def read_document(document: dict, *, attachment_id=None, page_start=None, page_end=None,
                        start_block=1, end_block=None, source_hash=None, max_chars=None, start_row=None, end_row=None,
                        body_only=False, block_id=None):
    from office_engine.blocks import answer_text, walk
    blocks, scope, error = _scope(document, attachment_id, page_start, page_end, body_only=body_only)
    if block_id is not None:
        scope['block_id'] = block_id
        if error is None:
            blocks = [block for block in blocks if block['id'] == block_id]
            if len(blocks) != 1:
                error = ('source_changed', 'stored_block_reference_unavailable')
        if error is None:
            scope['kind'] = 'source_block'
    base = {key: document.get(key) for key in ('content_id', 'source_kind', 'title', 'url', 'summary', 'attachments')}
    base.update(selected_scope=scope, block_index_basis='selected_scope', read_order='source',
                requested_max_chars=max_chars)
    if error:
        return {**base, 'status': error[0], 'reason': error[1], 'content': None,
                'has_more': False, 'related_images': [], 'next_arguments': None}
    digest = hashlib.sha256(json.dumps({'blocks': document['blocks'], 'scope': scope},
                           sort_keys=True, ensure_ascii=False, default=str).encode()).hexdigest()
    count = len(blocks)
    probe = READ_RESULT_FITS.get()
    base.update(content_chars=len('\n\n'.join(b.get('text', '') for b in blocks)), source_hash=digest,
                total_blocks=count, available_range={'start_block': 1, 'end_block': count},
                budget_mode='client_remaining_tokens' if probe else 'standalone_estimate', token_count_kind='estimate')
    if source_hash is not None and source_hash != digest:
        return {**base, 'status': 'source_changed', 'content': None, 'has_more': False, 'related_images': []}
    if start_block < 1 or (count and start_block > count) or (end_block is not None and end_block < start_block):
        return {**base, 'status': 'invalid_range', 'content': None, 'has_more': False, 'related_images': []}
    stop = min(end_block or count, count)
    selection = {'content_id': document['content_id']}
    if attachment_id is not None:
        selection['attachment_id'] = attachment_id
    if page_start is not None:
        selection.update(page_start=page_start, page_end=scope['page_end'])
    if end_block is not None:
        selection['end_block'] = end_block
    def result(last):
        selected = blocks[start_block-1:last]
        parts = []
        previous_location = None
        for b in selected:
            value = answer_text(b)
            if not value:
                continue
            if page_start is not None:
                location = (('slide', b['slide_number'], b['slide_number']) if scope['location_type'] == 'slide'
                            else ('page', b['page_start'], b.get('page_end') or b['page_start']))
                if location != previous_location:
                    label, first, final = location
                    number = str(first) if first == final else f'{first}-{final}'
                    parts.append(f'[Source {label} {number}]')
                    previous_location = location
            parts.append(value)
        content = '\n\n'.join(parts)
        images = []
        for b in walk(selected):
            if b['kind'] != 'figure' or not (b.get('image') or {}).get('asset_id'):
                continue
            image = b['image']; aid = image['asset_id']
            images.append({**image, 'reference': f'[그림:{aid}]', 'url': f'/api/notice-assets/{aid}/content'})
        has_more = last < stop
        complete = start_block == 1 and last == count
        return {**base, 'status': 'complete' if complete else 'partial', 'content': content,
                'content_scope': ('whole_document' if scope['kind']=='document' else scope['kind']) if complete else 'source_blocks',
                'returned_range': {'start_block': start_block, 'end_block': last,
                                   'char_start': selected[0]['start'] if selected else 0,
                                   'char_end': selected[-1]['end'] if selected else 0},
                'has_more': has_more, 'next_start_block': last+1 if has_more else None,
                'related_images': images,
                'block_locations': [{'block_id': b['id'], 'kind': b['kind'], 'origin': b.get('origin'),
                                     **{k: b.get(k) for k in ('page_start','page_end','slide_number','sheet_name','attachment_id','attachment_name')}} for b in selected],
                'next_action': 'documents_read' if has_more else None,
                'next_arguments': {**selection, 'start_block': last+1, 'source_hash': digest} if has_more else None}
    async def fits(value):
        if max_chars is not None and len(value['content']) > max_chars:
            return False
        return bool(await probe(value)) if probe else _estimated_tokens(value) <= 12000
    async def row_result():
        from common_tools.source_sections import units, table_context
        block=blocks[start_block-1]
        spans=units(block)
        first=1 if start_row is None else start_row
        final=len(spans) if end_row is None else end_row
        if (not block.get('table') or first<1 or final<first or final>len(spans)):
            return {**base,'status':'invalid_range','reason':'invalid_table_row_range',
                    'content':None,'has_more':False,'next_arguments':None}
        raw=answer_text(block)
        def value(last):
            more_rows=last<final
            more_blocks=end_row is None and start_block<stop
            nxt=({**selection,'start_block':start_block,'start_row':last+1,'source_hash':digest}
                 if more_rows else {**selection,'start_block':start_block+1,'source_hash':digest} if more_blocks else None)
            if more_rows and end_row is not None: nxt['end_row']=end_row
            fragment=raw[spans[first-1][0]:spans[last-1][1]]
            images=[]
            for child in walk([block]):
                image=child.get('image') or {}; aid=image.get('asset_id')
                if aid and f'[그림:{aid}]' in fragment:
                    images.append({**image,'reference':f'[그림:{aid}]','url':f'/api/notice-assets/{aid}/content'})
            return {**base,'status':'partial','content_scope':'table_rows',
                    'content':fragment,
                    'content_format':'exact_table_html_fragment',
                    'returned_range':{'start_block':start_block,'end_block':start_block,
                                      'row_start':first,'row_end':last,
                                      'block_html_char_start':spans[first-1][0],
                                      'block_html_char_end':spans[last-1][1]},
                    'table_context':table_context(block,first,last),
                    'block_locations':[{'block_id':block['id'],
                        **{k:block.get(k) for k in ('page_start','page_end','slide_number','sheet_name','attachment_id')}}],
                    'has_more':bool(nxt),'next_start_block':nxt['start_block'] if nxt else None,
                    'next_action':'documents_read' if nxt else None,'next_arguments':nxt,
                    'related_images':images}
        low,high=first-1,final
        while low<high:
            mid=(low+high+1)//2
            if await fits(value(mid)): low=mid
            else: high=mid-1
        if low<first:
            return {**base,'status':'row_exceeds_budget','content':None,
                    'required_chars':spans[first-1][1]-spans[first-1][0],
                    'has_more':True,'related_images':[],
                    'next_arguments':{**selection,'start_block':start_block,'start_row':first,
                        **({'end_row':end_row} if end_row is not None else {}),'source_hash':digest}}
        return value(low)
    if start_row is not None or end_row is not None:
        if not count:
            return {**base,'status':'invalid_range','content':None,'has_more':False}
        return await row_result()
    last = start_block-1
    for candidate in range(start_block, stop+1):
        if not await fits(result(candidate)):
            break
        last = candidate
    if last < start_block and count:
        if blocks[start_block-1].get("table") and blocks[start_block-1]["table"].get("rows",0)>1:
            return await row_result()
        return {**base, 'status': 'block_exceeds_budget', 'content': None, 'next_start_block': start_block,
                'required_chars': len(answer_text(blocks[start_block-1])), 'related_images': [],
                'next_arguments': {**selection, 'start_block': start_block, 'source_hash': digest}}
    return result(last)
