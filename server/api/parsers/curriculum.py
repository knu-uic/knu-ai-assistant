"""공통 PDF 추출 결과에 적용 입학연도·표 조회 정보를 붙인다."""
from __future__ import annotations

import hashlib
import re
from pathlib import Path

from bs4 import BeautifulSoup

from extractors.attachments import extract_pdf_bytes
from parsers.table_representations import representations

VERSION = 8
_INTAKE = re.compile(
    r"(?P<start>(?:19|20|21)\d{2})(?:\s*(?:학년도|년도|년))?"
    r"(?:\s*[~∼〜～–—-]\s*(?P<end>(?:19|20|21)\d{2}))?"
    r"\s*(?P<unit>학년도|년도|년|학번)\s*(?P<cohort>입학(?:자|생)|신입생|편입(?:생|학자))?\s*(?P<from>부터)?\s*(?:적용|대상)"
)
_COMPACT_INTAKE = re.compile(r'(?P<start>\d{2})(?:\s*[~∼〜～–—-]\s*(?P<end>\d{2}))?\s*(?:학년도|년도|년|학번)?\s*(?P<cohort>입학(?:자|생)|신입생|편입(?:생|학자))\s*(?P<from>부터)?\s*(?:적용|대상)')


def intake_range(text: str, reference_year: int | None = None) -> dict:
    """원문에 명시된 범위·단일 연도·'부터'를 구분한다."""
    match = _INTAKE.search(" ".join(text.split()))
    compact = False
    if match is not None and not match['cohort'] and match['unit'] != '학번':
        match = None
    if match is None and reference_year is not None:
        match = _COMPACT_INTAKE.search(' '.join(text.split()))
        compact = match is not None
    if not match:
        return {"year_label": None, "admission_year_start": None,
                "admission_year_end": None, "range_basis": "unknown"}
    start = int(match['start'])
    end = int(match['end']) if match['end'] else None
    if compact:
        century = reference_year // 100 * 100
        start += century
        end = end + century if end is not None else None
    if end is not None and end < start:
        raise ValueError(f"교육과정 적용 연도 범위가 역전되었습니다: {match[0]}")
    return {"year_label": match[0], "admission_year_start": start,
            "admission_year_end": end if end is not None else None if match['from'] else start,
            "range_basis": "explicit_range" if end is not None else "explicit_from" if match['from'] else "explicit_year"}


def resolve_applicable_years(parsed_years: list[dict]) -> list[dict]:
    """명시 범위는 그대로 유지. '부터'만 같은 PDF의 다음 개정 시작 연도로 닫는다."""
    results = [{**item, **intake_range(item.get('year_label') or '')} for item in parsed_years]
    starts = sorted({p['admission_year_start'] for p in results if p['admission_year_start'] is not None})
    for item in results:
        start, end = item['admission_year_start'], item['admission_year_end']
        if start is not None and item['range_basis'] == 'explicit_from':
            following = next((value for value in starts if value > start), None)
            if following is not None:
                end = item['admission_year_end'] = following - 1
                item['range_basis'] = 'from_until_next_revision'
        item['applicable_years'] = list(range(start, end + 1)) if start is not None and end is not None else []
    return results


def parse(pdf_path: str | Path) -> dict:
    path = Path(pdf_path)
    if not path.is_file():
        return {'years': []}
    data = path.read_bytes()
    html, meta = extract_pdf_bytes(data,path.name)
    if meta.get('review_required'):
        # Never replace a complete source snapshot with failed/partial pages.
        raise ValueError('교육과정 PDF 공통 추출 결과가 불완전합니다: '+str(meta.get('review_reason')))
    page_count = meta['document']['page_count']
    from office_engine.blocks import normalize,answer_text
    document=normalize(meta['document'])
    status = document.get('page_status')
    if status and [page['page'] for page in status] != list(range(1, page_count + 1)):
        raise ValueError('교육과정 PDF에 누락되거나 잘못된 페이지 번호가 있습니다.')
    if any(block['page_start'] is not None and not 1 <= block['page_start'] <= page_count
           for block in document['blocks']):
        raise ValueError('교육과정 PDF에 잘못된 원문 페이지 위치가 있습니다.')
    records=[]
    for number in range(1,page_count+1):
        blocks=[b for b in document['blocks'] if b.get('page_start')==number]
        body='\n\n'.join(v for b in blocks if (v:=answer_text(b,images=False)))
        text='\n'.join(b['text'] for b in blocks if b.get('origin')!='generated')
        native = (meta.get('native_page_texts') or ['']*page_count)[number-1]
        detected = intake_range(native) if native else intake_range(text)
        method = 'pdf_text' if native and detected['year_label'] else meta['document'].get('extraction_engine')
        if detected['year_label'] is None:
            detected = intake_range(text)
            method = meta['document'].get('extraction_engine')
        engine = meta['document'].get('extraction_engine')
        tables = representations(body,page_number=number,
            source_kind='native_pdf' if next((p.get('route') for p in meta['document'].get('page_status',[]) if p['page']==number), 'native' if engine=='pymupdf4llm' else '') in {'native','native_with_figures'} else 'unverified_pdf')
        records.append({'page_number':number,'document':{**document,'blocks':blocks},'markdown':text,'source_text':text,'native_text':native,
                        'table_representations':tables,**detected,
                        'label_source':method if detected['year_label'] else 'unknown'})
    # The cache stores JSON metadata and derived file paths, never duplicate PDF bytes.
    source_asset = {key:value for key,value in meta.items() if key not in {'raw_bytes','derived_assets','figure_contents'}}
    return {'version':VERSION,'page_count':page_count,
            'source_sha256':hashlib.sha256(data).hexdigest(),
            'content_format':'blocks','source_asset':source_asset,
            'derived_assets':meta.get('derived_assets') or [],
            'years':resolve_applicable_years(records)}



def render_text(parsed_year: dict) -> str:
    return (parsed_year.get('markdown') or parsed_year.get('markdown_table') or '').strip()
