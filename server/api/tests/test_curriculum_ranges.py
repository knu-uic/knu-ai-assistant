from dataclasses import dataclass
from copy import deepcopy

import pytest

from parsers.curriculum import intake_range
from parsers.curriculum_ranges import resolve_documents


@dataclass
class Document:
    label: str
    pdf_url: str
    revision_group: str | None = None


def bundle(label, *texts, group=None):
    return {'document': Document(label, 'https://test/' + label + '.pdf', group), 'parsed': {
        'years': [{'page_number': i, 'native_text': text, 'markdown': text} for i, text in enumerate(texts, 1)]}}


def pages(results):
    return [page for result in results for page in result['parsed']['years']]


@pytest.mark.parametrize('text', ['2026학년도 신입생부터 적용', '2026학번부터 적용', '2026학년도 입학생부터 적용'])
def test_freshman_wording_and_from(text):
    r = intake_range(text)
    assert r['admission_year_start'] == 2026 and r['admission_year_end'] is None


def test_compact_year_uses_reference_for_century_only():
    assert intake_range('26-29 입학자 적용')['admission_year_start'] is None
    r = intake_range('26-29 입학자 적용', reference_year=2026)
    assert (r['admission_year_start'], r['admission_year_end']) == (2026, 2029)
    assert intake_range('2026 교육과정표')['admission_year_start'] is None


def test_cross_document_revisions_and_continuation_pages():
    originals = [bundle('2022자료', '2022학년도 입학자부터 적용', '과목 계속'),
                 bundle('2025자료', '2025학년도 신입생부터 적용')]
    before = deepcopy(originals)
    r = pages(resolve_documents(originals, 'same_source'))
    assert [(p['admission_year_start'], p['admission_year_end']) for p in r] == [(2022, 2024), (2022, 2024), (2025, None)]
    assert r[1]['range_inheritance'] == 'document'
    assert r[0]['range_end_evidence'][0]['source_pdf_url'].endswith('2025자료.pdf')
    assert originals == before  # Raw per-file cache must not retain cross-PDF conclusions.


def test_page_specific_ranges_override_a_label_and_inherit_nearest_preceding_page():
    r = pages(resolve_documents([bundle('교과과정', '2021~2024학년도 입학자 적용', '계속',
        '2025학년도 입학자 적용', '계속')], 'source'))
    assert [(p['admission_year_start'],p['admission_year_end']) for p in r] == [(2021,2024),(2021,2024),(2025,2025),(2025,2025)]
    assert r[1]['range_anchor_page'] == 1 and r[3]['range_anchor_page'] == 3


def test_bare_document_year_is_not_intake_but_explicit_label_is():
    r = pages(resolve_documents([bundle('2026 교육과정표', '과목'),
        bundle('2021~2024 편입생 교육과정표', '과목')], 'source'))
    assert r[0]['range_status'] == 'unknown' and r[0]['admission_year_start'] is None
    assert r[1]['admission_type'] == 'transfer' and (r[1]['admission_year_start'],r[1]['admission_year_end']) == (2021,2024)
    assert r[1]['range_source'] == 'document_label'


def test_transfer_documents_do_not_close_or_conflict_with_regular_curriculum():
    r = pages(resolve_documents([bundle('2020 일반', '2020학년도 신입생부터 적용'),
        bundle('2021학번 편입생', '2021학년도 신입생부터 적용')], 'source'))
    assert r[0]['admission_year_end'] is None and not r[0]['range_conflicts']
    assert r[1]['admission_type'] == 'transfer'


def test_explicit_ranges_remain_and_only_overlapping_years_are_flagged():
    r = pages(resolve_documents([bundle('2025 교육과정', '25-29 입학자 적용'),
        bundle('2026 교육과정', '26-29 입학자 적용')], 'source'))
    assert [(p['admission_year_start'],p['admission_year_end']) for p in r] == [(2025,2029),(2026,2029)]
    assert r[0]['range_conflicts'][0]['start'] == 2026 and r[0]['range_conflicts'][0]['end'] == 2029
    assert r[0]['range_status'] == 'resolved_with_conflicts'


def test_different_revision_groups_are_independent():
    r = pages(resolve_documents([bundle('2020자료', '2020학년도 입학자부터 적용', group='A'),
        bundle('2025자료', '2025학년도 입학자부터 적용', group='B')], 'source'))
    assert r[0]['admission_year_end'] is None


def test_label_disagreement_requires_review_and_same_pdf_continuation_is_not_conflict():
    r = pages(resolve_documents([bundle('2022학번 대상', '2023학년도 입학자 적용')], 'source'))
    assert r[0]['range_status'] == 'conflict'
    r = pages(resolve_documents([bundle('2022자료', '2022~2024학년도 입학자 적용', '계속')], 'source'))
    assert all(not p['range_conflicts'] for p in r)
