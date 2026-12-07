"""Canonical blocks, source locations and plain-text search projections."""
from __future__ import annotations
import hashlib
import re
from pathlib import Path
from office_engine.blocks import build,normalize,LOCATION_KEYS,table_rows


_PDF_PAGE = re.compile(r"^\[PDF (\d+)페이지\]", re.MULTILINE)
_SLIDE = re.compile(r"^\[슬라이드 (\d+)\]")


def build_document(text='', *, filename='', source_digest=None, format_name=None, placements=(), page_count=None, blocks=None):
    if blocks is None:
        kind = format_name or Path(filename).suffix.lower().lstrip('.')
        blocks = []
        page = slide = None
        for value in str(text or '').split('\n\n'):
            if not value:
                continue
            item = {'kind': 'text', 'text': value}
            if kind == 'pdf':
                markers = list(_PDF_PAGE.finditer(value))
                # Explicit locations from an earlier stored extraction.
                if markers and markers[0].start() == 0:
                    page = int(markers[0][1])
                if page is not None:
                    item.update(page_start=page, page_end=page, location_method='legacy_page_marker')
                if markers:
                    page = int(markers[-1][1])
            if kind in {'ppt', 'pptx'}:
                if marker := _SLIDE.match(value):
                    slide = int(marker[1])
                if slide is not None:
                    item['slide_number'] = slide
            blocks.append(item)
    return build(blocks, filename=filename, source_digest=source_digest, format_name=format_name, page_count=page_count)


def web_body_document(text: str) -> dict:
    """Render older notice bodies with inline HTML tables as safe document blocks."""
    from office_engine.blocks import table_from_html

    blocks = []
    end = 0
    for match in re.finditer(r"<table\b[^>]*>.*?</table\s*>", text, re.IGNORECASE | re.DOTALL):
        try:
            table = table_from_html(match.group())
        except (TypeError, ValueError):
            continue
        before = text[end:match.start()].strip()
        if before:
            blocks.append({"kind": "text", "text": before})
        blocks.append({"kind": "table", "table": table})
        end = match.end()
    if not blocks:
        return build_document(text)
    if remaining := text[end:].strip():
        blocks.append({"kind": "text", "text": remaining})
    return build_document(blocks=blocks)


def document_from_meta(meta, text=None):
    existing = meta.get("document") or (meta.get("analysis") or {}).get("document")
    if isinstance(existing, dict):
        from extractors.attachment_pages import original_document_metadata
        existing = normalize(original_document_metadata(existing))
        return {**existing, "filename": meta.get("filename") or existing.get("filename"),
                "sha256": hashlib.sha256(meta["raw_bytes"]).hexdigest() if meta.get("raw_bytes") is not None else existing.get("sha256")}
    raw = meta.get("raw_bytes")
    return build_document(meta.get("extracted_text", "") if text is None else text,
                          filename=meta.get("filename", ""),
                          source_digest=hashlib.sha256(raw).hexdigest() if raw is not None else None,
                          placements=[a.get("figure") or {} for a in meta.get("derived_assets") or []])



def source_units(document):
    from extractors.attachment_pages import original_document_metadata
    document=normalize(original_document_metadata(document))
    groups=[]
    for block in document['blocks']:
        key=tuple(block.get(k) for k in ('page_start','page_end','slide_number','sheet_name'))
        if not groups or groups[-1][0]!=key:groups.append((key,[]))
        groups[-1][1].append(block)
    for _,blocks in groups:
        value='';spans=[]
        for block in blocks:
            if block['kind']=='figure':continue
            if value:value+='\n\n'
            start=len(value);value+=block['text']
            span = {'block_id':block['id'],'order':block['order'],'kind':block['kind'],'origin':block['origin'],
                'start':start,'end':len(value),'source_start':block['start'],**{k:block[k] for k in LOCATION_KEYS if k in block}}
            span.update({key: block[key] for key in ('text_role', 'section_id', 'list_item_ends') if key in block})
            if block.get('extraction_method') == 'mineru_ocr' or block.get('parent_image_sha256'):
                span.setdefault('text_role', 'ocr')
            if block.get('table') is not None:
                span['table_rows']=table_rows(block['table'])
                span['table_caption']=block['table'].get('caption','')
            if block.get('location_method') == 'legacy_page_marker':
                markers = [(marker.start(), int(marker[1])) for marker in _PDF_PAGE.finditer(block['text']) if marker.start()]
                if markers:
                    locations = [(0, block.get('page_start')), *markers, (len(block['text']), None)]
                    for (begin, page), (end, _) in zip(locations, locations[1:]):
                        spans.append({**span, 'start':start+begin, 'end':start+end, 'source_start':block['start']+begin,
                                      'page_start':page, 'page_end':page})
                    continue
            spans.append(span)
        if not value.strip():continue
        starts=[b['page_start'] for b in blocks if b.get('page_start') is not None]
        metadata={'version':3,'filename':document.get('filename'),'sha256':document.get('sha256'),'asset_id':document.get('asset_id'),
            'page_basis':document.get('page_basis'),'page_start':min(starts) if starts else None,
            'page_end':max((b.get('page_end') or b['page_start'] for b in blocks if b.get('page_start') is not None),default=None),
            'slide_number':blocks[0].get('slide_number'),'sheet_name':blocks[0].get('sheet_name'),
            'spans':spans,'image_refs':[b['image'] for b in blocks if b['kind']=='figure']}
        from extractors.attachment_pages import pagination_metadata
        if mapping_version := document.get('page_mapping_version'):
            metadata['page_mapping_version'] = mapping_version
        metadata.update(pagination_metadata(document.get('filename'),document))
        yield value,metadata
