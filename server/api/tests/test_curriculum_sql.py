"""Native intake ranges and complete-page SQL evidence."""
import pytest

from parsers.curriculum import intake_range, resolve_applicable_years


@pytest.mark.parametrize('label, start, end', [
    ('2021 ~ 2024학년도 입학자 적용', 2021, 2024),
    ('2011~2014학년도 입학자부터 적용', 2011, 2014),
    ('2025학년도 입학자 적용', 2025, 2025),
    ('2026학년도 입학자 적용', 2026, 2026),
    ('2025학년도 입학자부터 적용', 2025, None),
    ('원문에 적용 연도 없음', None, None),
])
def test_intake_range_uses_explicit_source(label, start, end):
    parsed = intake_range(label)
    assert (parsed['admission_year_start'], parsed['admission_year_end']) == (start, end)


def test_explicit_end_survives_missing_and_nonconsecutive_next_revisions():
    pages = resolve_applicable_years([
        {'year_label': '2021~2024학년도 입학자 적용', 'page_number': 5},
        {'year_label': None, 'page_number': 6},
        {'year_label': '2028학년도 입학자 적용', 'page_number': 7}])
    assert pages[0]['applicable_years'] == [2021, 2022, 2023, 2024]
    assert pages[1]['applicable_years'] == [] and pages[2]['applicable_years'] == [2028]


def test_from_revision_keeps_continuation_pages_and_closes_at_next_revision():
    pages = resolve_applicable_years([
        {'year_label': '2015학년도 입학자부터 적용', 'page_number': 1},
        {'year_label': '2015학년도 입학자부터 적용', 'page_number': 2},
        {'year_label': '2017학년도 입학자 적용', 'page_number': 3}])
    assert [p['applicable_years'] for p in pages] == [[2015, 2016], [2015, 2016], [2017]]


def test_bad_range_is_not_silently_repaired():
    with pytest.raises(ValueError): intake_range('2024~2021학년도 입학자 적용')
