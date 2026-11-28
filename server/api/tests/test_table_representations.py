import json
from copy import deepcopy

import pytest

from parsers.table_representations import representations, calculate_cells, page_view


def source():
    return '''제목과 주석 원문
<table><tr><th rowspan="2">구분</th><th rowspan="2">과목</th><th colspan="2">2학년</th></tr>
<tr><th>Ⅰ</th><th>Ⅱ</th></tr>
<tr><td rowspan="2">전공</td><td>자료구조</td><td rowspan="2">3</td><td>2</td></tr>
<tr><td>운영체제</td><td>3(4)</td></tr></table>'''


def test_original_cells_are_not_expanded_but_search_values_are():
    original = source()
    table = representations(original, page_number=5)[0]
    number = next(c for c in table['cells'] if c['text'] == '3')
    assert number['rowspan'] == 2 and number['row'] == 3 and number['column'] == 3
    assert table['row_cell_refs'][2][2] == table['row_cell_refs'][3][2] == number['cell_id']
    assert table['search_text'].count('2학년 / Ⅰ: 3') == 2
    assert table['search_text'].count('구분: 전공') == 2
    assert table['page_number'] == 5 and table['coordinate_basis'] == 'extracted_table_grid'
    assert original == source() and 'rowspan="2"' in table['source_html']


def test_repeated_references_are_deduplicated_before_calculation():
    table = representations(source(), source_kind='native_pdf')[0]
    cid = next(c['cell_id'] for c in table['cells'] if c['text'] == '3')
    before = deepcopy(table)
    result = calculate_cells(table, [cid, cid])
    assert result['result'] == '3' and result['original_cell_count'] == 1
    assert table == before
    assert calculate_cells(table, [cid, cid], 'count')['result'] == 1


def test_compound_numeric_text_is_not_interpreted():
    table = representations(source(), source_kind='native_pdf')[0]
    cell = next(c for c in table['cells'] if c['text'] == '3(4)')
    assert cell['numeric_value'] is None and cell['text'] == '3(4)'
    result = calculate_cells(table, [cell['cell_id']])
    assert result['status'] == 'uninterpreted_numeric_text' and result['result'] is None


def test_ocr_and_unverified_tables_are_not_calculation_inputs():
    for kind in ('ocr', 'unverified_pdf'):
        table = representations(source(), source_kind=kind)[0]
        assert calculate_cells(table, [table['cells'][0]['cell_id']]) == {'status': 'requires_review', 'result': None}


def test_views_keep_original_separate_from_search_and_cells():
    original = source(); tables = representations(original)
    item = {'table_representations': tables}
    assert page_view(item, original) == original
    assert '2학년 / Ⅰ: 3' in page_view(item, original, 'search')
    cells = json.loads(page_view(item, original, 'cells'))
    assert cells[0]['cells'] == tables[0]['cells']
    assert 'search_rows' not in cells[0] and 'source_html' not in cells[0]
    with pytest.raises(ValueError, match='재수집'): page_view({}, original, 'cells')
    assert page_view({}, original, 'source') == original


def test_multiple_tables_have_stable_unique_ids_and_nested_tables_stay_uninterpreted():
    original = source() + '<table><tr><td><table><tr><td>nested</td></tr></table></td></tr></table>'
    tables = representations(original)
    assert len(tables) == 2 and tables[0]['table_id'] != tables[1]['table_id']
    assert tables == representations(original)
    assert tables[1]['calculation_status'] == 'unsupported_nested_table' and not tables[1]['cells']


@pytest.mark.parametrize('span', ['0', '-1', '9999'])
def test_invalid_rowspan_is_rejected(span):
    with pytest.raises(ValueError): representations(f'<table><tr><td rowspan="{span}">1</td></tr></table>')


def test_numeric_identity_preserves_precision_and_rejects_unknown_ids():
    table = representations('<table><tr><th>값</th></tr><tr><td>0.1</td></tr><tr><td>0.2</td></tr></table>', source_kind='native_pdf')[0]
    ids = [c['cell_id'] for c in table['cells'] if c['numeric_status'] == 'number']
    assert calculate_cells(table, ids)['result'] == '0.3'
    with pytest.raises(ValueError): calculate_cells(table, ['invented'])


def test_markdown_table_keeps_search_and_original_cell_origins():
    original = '| 과목 | 학점 |\n| --- | --- |\n| 자료구조 | 3 |'
    table = representations(original)[0]
    assert '학점: 3' in table['search_text']
    assert len(table['cells']) == 4 and table['row_count'] == 2


def test_curriculum_parser_keeps_views_from_common_pdf_extractor(monkeypatch, tmp_path):
    from parsers import curriculum
    path = tmp_path / 'curriculum.pdf';path.write_bytes(b'pdf')
    from office_engine.blocks import build, table_from_html
    document = build([{'kind':'table','table':table_from_html(source()),'page_start':1}],
                     filename=path.name, page_count=1, extraction_engine='pymupdf4llm')
    monkeypatch.setattr(curriculum,'extract_pdf_bytes',lambda *a:(document['text'],{'document':document}))
    parsed=curriculum.parse(path)
    assert parsed['version']==curriculum.VERSION
    assert parsed['years'][0]['markdown']==document['text']
    assert parsed['years'][0]['table_representations'][0]['cells']
