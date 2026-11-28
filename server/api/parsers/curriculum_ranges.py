"""Resolve source-supported intake ranges across PDFs from one curriculum source."""
from copy import deepcopy
import re

from bs4 import BeautifulSoup

from parsers.curriculum import intake_range

_LABEL_COHORT = re.compile(r'(?P<start>(?:19|20|21)\d{2})(?:\s*[~∼〜～–—-]\s*(?P<end>(?:19|20|21)\d{2}))?\s*(?:학년도|년도|년|학번)?\s*(입학(?:자|생)|신입생|편입(?:생|학자))')


def _page_range(item, label):
    reference = re.search(r'(?:19|20|21)\d{2}', label)
    reference_year = int(reference[0]) if reference else None
    for field in ('native_text', 'source_text', 'markdown', 'year_label'):
        text = item.get(field) or ''
        if field == 'markdown':
            soup = BeautifulSoup(text, 'html.parser')
            for description in soup.find_all('description'): description.decompose()
            text = soup.get_text(' ', strip=True)
        found = intake_range(text, reference_year=reference_year)
        if found['admission_year_start'] is not None:
            return {**found, 'range_source': field, 'range_status': 'resolved',
                    'year_normalization_reference': reference_year if re.match(r'\d{2}(?!\d)', found['year_label']) else None}
    # Parsed fields from an earlier compatible parser; no bare filename-year inference.
    if item.get('admission_year_start') is not None:
        return {key: item.get(key) for key in ('year_label', 'admission_year_start', 'admission_year_end', 'range_basis')}
    if not item.get('native_text') and item.get('applicable_years'):
        years = item['applicable_years']
        return {'year_label': item.get('year_label'), 'admission_year_start': min(years),
                'admission_year_end': max(years), 'range_basis': 'provided_applicable_years', 'range_source': 'parsed_metadata'}
    return None


def _label_range(label):
    found = intake_range(label)
    if found['admission_year_start'] is None:
        match = _LABEL_COHORT.search(label)
        if not match: return None
        start = int(match['start']); end = int(match['end'] or start)
        if end < start: raise ValueError('문서 표시명의 적용 연도 범위가 역전됐습니다.')
        found = {'year_label': match[0], 'admission_year_start': start, 'admission_year_end': end,
                 'range_basis': 'explicit_document_label'}
    return {**found, 'range_source': 'document_label', 'range_status': 'resolved'}


def resolve_documents(bundles, source_code):
    """Return independent results; cached per-file extraction is never mutated."""
    result = []
    all_pages = []
    for bundle in bundles:
        document = bundle['document']; parsed = deepcopy(bundle['parsed'])
        admission_type = 'transfer' if '편입' in document.label else 'freshman'
        group = getattr(document, 'revision_group', None) or 'default'
        # Different labelled programs in a selector must not close each other's revisions.
        groups = [word for word in ('대학원', '야간', '복수전공', '부전공') if word in document.label]
        group_key = (source_code, group, admission_type, *groups)
        pages = parsed.get('years') or []
        ranges = [_page_range(page, document.label) for page in pages]
        unique = {(r['admission_year_start'], r['admission_year_end'], r['range_basis']) for r in ranges if r}
        document_range = next((r for r in ranges if r), None) if len(unique) == 1 else None
        label_range = _label_range(document.label)
        previous = None
        for page, found in zip(pages, ranges):
            inherited = None
            if found is None:
                if document_range is not None: found = dict(document_range); inherited = 'document'
                elif previous is not None: found = dict(previous); inherited = 'preceding_page'
                elif label_range is not None: found = dict(label_range); inherited = 'document_label'
            else:
                previous = {**found, 'range_anchor_page': page['page_number']}
            if found is None:
                found = {'year_label': None, 'admission_year_start': None, 'admission_year_end': None,
                         'range_basis': 'unknown', 'range_status': 'unknown'}
            page.update(found, admission_type=admission_type, revision_group=list(group_key),
                        range_status=found.get('range_status', 'resolved'), range_conflicts=[], range_issues=[])
            if inherited:
                page['range_inheritance'] = inherited
                anchor = next((p['page_number'] for p, r in zip(pages, ranges) if r == document_range), None)
                page['range_anchor_page'] = found.get('range_anchor_page') or anchor
            if label_range and found['admission_year_start'] is not None:
                if label_range['admission_year_start'] != found['admission_year_start'] or (
                    found['admission_year_end'] is not None and label_range['admission_year_end'] is not None
                    and label_range['admission_year_end'] != found['admission_year_end']):
                    page['range_status'] = 'conflict'
                    page['range_issues'].append('document_label_disagrees_with_page')
            all_pages.append((page, document.pdf_url, group_key))
        result.append({**bundle, 'parsed': parsed})
    for page, url, group in all_pages:
        start = page['admission_year_start']
        if start is not None and page['range_basis'] == 'explicit_from':
            next_start = min((p['admission_year_start'] for p, other_url, other_group in all_pages
                if other_group == group and p['admission_year_start'] is not None
                and p['range_status'] != 'conflict' and p['admission_year_start'] > start), default=None)
            if next_start is not None:
                page.update(admission_year_end=next_start - 1, range_basis='from_until_next_revision')
                page['range_end_evidence'] = [{'source_pdf_url': other_url, 'page_number': p['page_number'],
                    'year_label': p['year_label'], 'start': next_start} for p, other_url, other_group in all_pages
                    if other_group == group and p['admission_year_start'] == next_start]
        end = page['admission_year_end']
        page['applicable_years'] = list(range(start, end + 1)) if start is not None and end is not None else []
    # Explicit ranges survive overlaps. Only the conflicting years require review.
    for page, url, group in all_pages:
        if page['admission_year_start'] is None: continue
        for other, other_url, other_group in all_pages:
            if group != other_group or page is other or other['admission_year_start'] is None: continue
            if url == other_url and (page['admission_year_start'], page['admission_year_end']) == (other['admission_year_start'], other['admission_year_end']): continue
            low = max(page['admission_year_start'], other['admission_year_start'])
            high = min(page['admission_year_end'] or 9999, other['admission_year_end'] or 9999)
            if low <= high:
                conflict = {'start': low, 'end': None if high == 9999 else high, 'source_pdf_url': other_url,
                            'page_number': other['page_number'], 'year_label': other['year_label']}
                if conflict not in page['range_conflicts']: page['range_conflicts'].append(conflict)
        if page['range_conflicts'] and page['range_status'] == 'resolved': page['range_status'] = 'resolved_with_conflicts'
    return result
