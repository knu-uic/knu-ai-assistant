import asyncio
from copy import deepcopy
from pathlib import Path
import json
import os
import subprocess

import pytest

from common_tools.spreadsheet_contracts import ExcelQueryArguments
from common_tools.spreadsheets import query_workbook, column_id


def cell(value, kind=None):
    kind = kind or ('numeric' if isinstance(value, (int, float)) else 'string')
    return {'type': kind, 'value': value, 'display': str(value), 'formula': None}


def book():
    return {'formula_policy': 'stored_cache_only; no recalculation', 'sheets': [{
        'name': '도서', 'last_column': 4, 'merged_ranges': [], 'rows': [
            {'row': 1, 'cells': {'A': cell('도서목록')}},
            {'row': 3, 'cells': dict(zip('ABCD', map(cell, ['서명', '발행년', '가격', '번호'])) )},
            {'row': 4, 'cells': dict(zip('ABCD', map(cell, ['첫 책', 2019, 100, '001'])))},
            {'row': 5, 'cells': dict(zip('ABCD', map(cell, ['다른 책', 2020, 300, '002'])))},
            {'row': 8, 'cells': dict(zip('ABCD', map(cell, ['마지막 책', 2019, 200, '003'])))},
            {'row': 9, 'cells': {}},
        ]}]}


def arguments(**kwargs):
    return ExcelQueryArguments(action='aggregate', sheet='도서', header_start=3,
        function='count', **kwargs)


def test_inspect_preserves_source_rows_and_does_not_choose_header():
    result = query_workbook(book(), ExcelQueryArguments())
    assert 'header_start' not in result
    assert [r['row'] for r in result['sheets'][0]['preview_rows']] == [1, 3, 4, 5, 8, 9]
    assert result['sheets'][0]['column_ids'] == ['A', 'B', 'C', 'D']
    result = query_workbook(book(), ExcelQueryArguments(sheet='도서', preview_start=4))
    assert result['sheets'][0]['preview_rows'][0]['row'] == 4


def test_whole_sheet_count_and_first_last_are_not_paginated_or_vector_based():
    original = book(); before = deepcopy(original)
    result = query_workbook(original, arguments(filters=[{'column': 'B', 'value': 2019}], first_last_column='A'))
    assert result['result'] == 2 and result['examined_rows'] == 3
    assert result['first']['row'] == 4 and result['last']['cell']['value'] == '마지막 책'
    assert original == before


@pytest.mark.parametrize(('function', 'expected'), [('sum', 600), ('mean', 200), ('min', 100), ('max', 300)])
def test_numeric_aggregates(function, expected):
    args = arguments().model_copy(update={'function': function, 'column': 'C'})
    assert query_workbook(book(), args)['result'] == expected


def test_row_lookup_and_identifier_leading_zero():
    args = ExcelQueryArguments(action='rows', sheet='도서', header_start=3,
        filters=[{'column': 'D', 'value': '001'}], limit=1)
    result = query_workbook(book(), args)
    assert result['matched_rows'] == 1 and result['rows'][0]['row'] == 4
    assert query_workbook(book(), args.model_copy(update={'filters': []}))['next_offset'] == 1
    args = ExcelQueryArguments(action='rows', sheet='도서', header_start=3,
        filters=[{'column': 'D', 'value': 1}])
    assert query_workbook(book(), args)['matched_rows'] == 0


def test_missing_formula_cache_and_errors_prevent_definitive_count():
    original = book(); original['sheets'][0]['rows'][2]['cells']['B'] = cell(None, 'missing_formula_cache')
    result = query_workbook(original, arguments(filters=[{'column': 'B', 'value': 2019}]))
    assert result['status'] == 'incomplete' and result['result'] is None
    assert result['uncertain_filter_rows'] == [4]


def test_invalid_numeric_value_is_not_silently_ignored_and_blank_is_explicit():
    original = book(); original['sheets'][0]['rows'][2]['cells']['C'] = cell('오류')
    args = arguments().model_copy(update={'function': 'mean', 'column': 'C'})
    result = query_workbook(original, args)
    assert result['result'] is None and result['invalid_value_row_count'] == 1
    original['sheets'][0]['rows'][2]['cells']['C'] = cell(None, 'blank')
    result = query_workbook(original, args)
    assert result['result'] == 250 and result['status'] == 'ok_with_blank_exclusions'
    assert result['blank_value_row_count'] == 1


def test_multirow_merged_headers_expand_only_in_headers():
    original = book(); sheet = original['sheets'][0]
    sheet['rows'].insert(1, {'row': 2, 'cells': {'A': cell('도서 정보')}})
    sheet['merged_ranges'] = [{'row_start': 2, 'row_end': 2, 'column_start': 'A', 'column_end': 'D'}]
    result = query_workbook(original, arguments().model_copy(update={'header_start': 2, 'header_end': 3}))
    assert result['columns'][1]['header'] == '도서 정보 / 발행년' and result['result'] == 3
    sheet['merged_ranges'].append({'row_start': 4, 'row_end': 5, 'column_start': 'A', 'column_end': 'A'})
    result = query_workbook(original, arguments())
    assert result['result'] is None and result['status'] == 'merged_data_requires_range_selection'


@pytest.mark.parametrize('extra', [{'sheet': '없는 시트'}, {'header_start': 7}, {'data_start': 100}, {'header_end': 100}, {'data_end': 100}, {'column': 'ZZ', 'function': 'sum'}])
def test_invalid_source_ranges_and_columns(extra):
    with pytest.raises(ValueError): query_workbook(book(), arguments().model_copy(update=extra))


@pytest.mark.parametrize('payload', [
    {'action': 'aggregate'}, {'action': 'rows', 'sheet': 'x'},
    {'action': 'aggregate', 'sheet': 'x', 'header_start': 1, 'function': 'sum'},
    {'action': 'inspect', 'filters': [{'column': 'A', 'value': 1}]},
    {'action': 'aggregate', 'sheet': 'x', 'header_start': 1, 'function': 'count', 'limit': 1},
    {'action': 'aggregate', 'sheet': 'x', 'header_start': 1, 'function': 'count', 'sql': 'delete'},
])
def test_schema_rejects_ambiguous_or_executable_requests(payload):
    with pytest.raises(ValueError): ExcelQueryArguments(**payload)


def test_client_excel_tool_routes_real_calculation(monkeypatch):
    from interfaces.http.client.chat import _tool_catalog
    monkeypatch.setattr('adapters.knu_documents.load_attachment', lambda _: {
        'data': b'original', 'filename': 'books.xlsx', 'attachment_id': 1,
        'notice_id': 9, 'notice_title': '도서목록', 'sha256': 'sha', 'download_url': '/content'})
    monkeypatch.setattr('extractors.excel_cells.read_workbook', lambda *_: book())
    async def run():
        catalog, allowed = await _tool_catalog()
        tool = allowed['spreadsheets_query']
        result = await tool.run({'file_ref':'knu:file:1',**arguments(filters=[{'column': 'B', 'value': 2019}]).model_dump()})
        return result.structured_content, catalog
    result, catalog = asyncio.run(run())
    assert result['result'] == 2 and result['file_ref'] == 'knu:file:1'
    assert result['retrieval_method'] == 'original_excel_cells'
    assert 'spreadsheets_query' in str(catalog)


def test_only_excel_extensions_use_native_cell_path():
    from extractors.excel_cells import read_workbook
    with pytest.raises(ValueError, match='XLS'): read_workbook(b'', 'table.pdf')
    assert column_id(27) == 'AA'


@pytest.mark.parametrize('extension', ['xls', 'xlsx'])
def test_real_office_typed_cells_cached_formula_dates_and_aggregates(tmp_path, extension):
    from extractors.excel_cells import read_workbook,read_sheet_names
    source=Path(__file__).parent/'fixtures/office/controls'/('typed.'+extension)
    raw=read_workbook(source.read_bytes(),source.name)
    assert read_sheet_names(source.read_bytes(),source.name)==['Values','캠퍼스 코드','빈 숨김 시트']
    indexed={r['row']:r['cells'] for r in raw['sheets'][0]['rows']}
    assert indexed[2]['A']['value']=='001' and indexed[2]['B']['value']==0
    assert indexed[3]['B']['value']==5 and indexed[3]['B']['formula']=='2+3'
    assert indexed[4]['B']['type']=='date' and indexed[5]['B']['type']=='error'
    if extension=='xlsx':assert indexed[6]['B']['type']=='missing_formula_cache'
    args=ExcelQueryArguments(action='aggregate',sheet='Values',header_start=1,data_end=3,function='sum',column='B')
    result=query_workbook(raw,args)
    assert result['result']==5 and result['numeric_rows']==2
    assert query_workbook(raw,args.model_copy(update={'data_end':5}))['status']=='incomplete'


def test_workbook_catalog_is_deduplicated_and_read_failure_is_explicit(monkeypatch):
    from adapters import knu_spreadsheets as excel

    seen = []
    def sources(ids):
        seen.append(ids)
        return [{'attachment_id': n, 'filename': f'{n}.xlsx', 'content_id': 13} for n in ids]
    monkeypatch.setattr(excel, 'excel_sources', sources)
    monkeypatch.setattr(excel, 'load_attachment', lambda n: {'data': bytes([n]), 'filename': f'{n}.xlsx'})
    def names(data, filename):
        if data == bytes([2]): raise ValueError('broken')
        return ['대학 코드', '캠퍼스 코드']
    monkeypatch.setattr(excel, 'read_sheet_names', names)
    result = excel.workbook_catalog([1, 1, 2])
    assert seen == [[1, 2]]
    assert result[0]['sheet_names'] == ['대학 코드', '캠퍼스 코드']
    assert result[0]['sheet_count'] == 2
    assert result[1]['status'] == 'unavailable' and result[1]['sheet_names'] is None
    assert result[1]['inspect_arguments'] == {'file_ref':'knu:file:2','action':'inspect'}
