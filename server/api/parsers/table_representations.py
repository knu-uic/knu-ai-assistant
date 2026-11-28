"""Separate search text from original table cells. Never calculate a search grid."""
from decimal import Decimal
import hashlib
import re

from embedding.search_inputs import _table_soup, _headers, _prefix

VERSION = 1
_NUMBER = re.compile(r'^[+-]?(?:\d+(?:\.\d*)?|\.\d+)$')


def representations(text, *, page_number=None, source_kind='unverified', filename=None):
    soup = _table_soup(text)
    tables = [t for t in soup.find_all('table') if t.find_parent('table') is None]
    result = []
    for index, table in enumerate(tables, 1):
        identity = hashlib.sha256(text.encode()).hexdigest()[:20] + '-' + str(index)
        rows = [r for r in table.find_all('tr') if r.find_parent('table') is table]
        model = {'version': VERSION, 'table_id': identity, 'page_number': page_number,
            'source_kind': source_kind, 'coordinate_basis': 'extracted_table_grid',
            'source_html': str(table), 'row_count': len(rows), 'column_count': 0,
            'cells': [], 'row_cell_refs': [], 'search_rows': [], 'warnings': [],
            'calculation_status': 'requires_review' if source_kind != 'native_pdf' else 'structurally_valid'}
        if table.find('table'):
            model.update(calculation_status='unsupported_nested_table', warnings=['nested_table'])
            result.append(model);continue
        pending = {}
        for ri, row in enumerate(rows, 1):
            refs = {col: cid for col, (until, cid) in pending.items() if until >= ri}
            column = 1
            for cell in row.find_all(['td', 'th'], recursive=False):
                width = int(cell.get('colspan') or 1); height = int(cell.get('rowspan') or 1)
                if not 1 <= width <= 10000 or not 1 <= height <= len(rows) - ri + 1:
                    raise ValueError('표 셀 병합 범위가 원본 표 범위를 벗어났습니다.')
                while any(c in refs for c in range(column, column + width)):
                    column += 1
                if column + width > 10001:
                    raise ValueError('표 열 수가 한도를 초과했습니다.')
                value = cell.get_text(' ', strip=True)
                cell_id = f'{identity}:r{ri}:c{column}'
                numeric_status = 'number' if _NUMBER.fullmatch(value) else 'empty' if not value else 'uninterpreted_text'
                model['cells'].append({'cell_id': cell_id, 'row': ri, 'column': column,
                    'rowspan': height, 'colspan': width, 'text': value, 'is_header': cell.name == 'th',
                    'numeric_status': numeric_status, 'numeric_value': value if numeric_status == 'number' else None})
                for c in range(column, column + width):
                    refs[c] = cell_id
                    if height > 1: pending[c] = (ri + height - 1, cell_id)
                column += width
            model['row_cell_refs'].append(refs)
        columns = max((max(refs, default=0) for refs in model['row_cell_refs']), default=0)
        model['column_count'] = columns
        cells = {c['cell_id']: c for c in model['cells']}
        # Repeated search values reference one physical extracted cell, not copies.
        refs = [[row.get(c) for c in range(1, columns + 1)] for row in model['row_cell_refs']]
        model['row_cell_refs'] = refs
        grid = [[cells[cid]['text'] if cid else '' for cid in row] for row in refs]
        context_rows, labels, basis = _headers(table, grid, cell_ids=refs)
        model['header_basis'] = basis
        model['headers'] = labels
        prefix = _prefix(text, table, filename)
        for ri, (row, references) in enumerate(zip(grid, refs), 1):
            if ri - 1 in context_rows:
                content = ' | '.join(dict.fromkeys(v for v in row if v))
            else:
                pairs = []
                for ci, value in enumerate(row):
                    if not value: continue
                    label = labels[ci] if ci < len(labels) else ''
                    pairs.append(f'{label}: {value}' if label else value)
                content = '; '.join(pairs)
            model['search_rows'].append({'row': ri, 'text': content,
                'cell_ids': list(dict.fromkeys(cid for cid in references if cid))})
        model['search_text'] = '\n'.join([prefix, *(r['text'] for r in model['search_rows'])]).strip()
        result.append(model)
    return result


def calculate_cells(table, cell_ids, function='sum'):
    """An explicit cell selection; no inferred units, ranges, or row semantics."""
    if function not in {'count', 'sum', 'mean', 'min', 'max'}:
        raise ValueError('지원하지 않는 집계입니다.')
    if table['calculation_status'] != 'structurally_valid':
        return {'status': 'requires_review', 'result': None}
    cells = {c['cell_id']: c for c in table['cells']}
    selected = list(dict.fromkeys(cell_ids))
    if any(cid not in cells for cid in selected): raise ValueError('원본 표에 없는 셀 ID입니다.')
    if function == 'count':
        return {'status': 'ok', 'result': len(selected), 'original_cell_count': len(selected)}
    unsupported = [cid for cid in selected if cells[cid]['numeric_status'] not in {'number', 'empty'}]
    if unsupported:
        return {'status': 'uninterpreted_numeric_text', 'result': None, 'cell_ids': unsupported}
    values = [Decimal(cells[cid]['numeric_value']) for cid in selected if cells[cid]['numeric_status'] == 'number']
    if not values: return {'status': 'no_numeric_values', 'result': None}
    number = {'sum': lambda: sum(values), 'mean': lambda: sum(values) / len(values),
        'min': lambda: min(values), 'max': lambda: max(values)}[function]()
    return {'status': 'ok', 'result': str(number), 'original_cell_count': len(values),
            'blank_cell_count': sum(cells[cid]['numeric_status'] == 'empty' for cid in selected)}


def table_summaries(tables):
    return [{key: table[key] for key in ('table_id', 'page_number', 'source_kind', 'coordinate_basis',
        'row_count', 'column_count', 'calculation_status')} for table in tables]


def page_view(item, source_content, representation='source'):
    if representation == 'source':
        if item.get('document'):
            from office_engine.blocks import answer_text
            return '\n\n'.join(v for b in item['document']['blocks'] if (v:=answer_text(b)))
        return source_content
    tables = item.get('table_representations')
    if tables is None:
        raise ValueError('해당 자료는 표 표현 분리 이전에 저장됐습니다. 교과과정을 재수집하세요.')
    if representation == 'search':
        return '\n\n'.join(t.get('search_text') or '' for t in tables)
    if representation == 'cells':
        import json
        return json.dumps([{
            key: value for key, value in table.items() if key not in {'source_html', 'search_rows', 'search_text', 'row_cell_refs'}
        } for table in tables], ensure_ascii=False)
    raise ValueError('지원하지 않는 페이지 표현입니다.')
