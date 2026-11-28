"""Deterministic sheet operations over supplied cells, independent of their storage."""
from decimal import Decimal,InvalidOperation
from common_tools.spreadsheet_contracts import ExcelQueryArguments
BAD_TYPES={'error','missing_formula_cache'}

def column_id(number):
    result = ''
    while number:
        number, rem = divmod(number - 1, 26)
        result = chr(65 + rem) + result
    return result


def column_number(value):
    n = 0
    for ch in value:
        n = n * 26 + ord(ch) - 64
    return n


def blank(cell):
    return not cell or cell.get('type') == 'blank' or (cell.get('value') in (None, '') and cell.get('type') not in BAD_TYPES)


def numeric(value):
    if isinstance(value, bool) or value is None:
        return None
    try:
        number = Decimal(str(value).strip())
        return number if number.is_finite() else None
    except InvalidOperation:
        return None


def matches(cell, condition):
    if cell and cell.get('type') in BAD_TYPES:
        return None
    value = cell.get('value') if cell else None
    expected = condition.value
    if condition.operator in {'gt', 'gte', 'lt', 'lte'}:
        left, right = numeric(value), numeric(expected)
        if left is None or right is None:
            return False if blank(cell) else None
        return {'gt': left > right, 'gte': left >= right, 'lt': left < right, 'lte': left <= right}[condition.operator]
    if condition.operator == 'contains':
        return str(expected).casefold() in str(value if value is not None else '').casefold()
    # Text identifiers retain leading zeros; numeric cells can match a typed or textual number.
    if cell and cell.get('type') == 'numeric':
        equal = numeric(value) == numeric(expected) if numeric(expected) is not None else False
    elif isinstance(value, bool) or isinstance(expected, bool):
        equal = type(value) is type(expected) and value == expected
    else:
        equal = str(value if value is not None else '').strip().casefold() == str(expected).strip().casefold()
    return equal if condition.operator == 'eq' else not equal


def query_workbook(book, args: ExcelQueryArguments):
    sheets = book['sheets']
    if args.sheet is not None:
        sheets = [s for s in sheets if s['name'] == args.sheet]
        if not sheets:
            raise ValueError('원본에 해당 시트가 없습니다.')
    if args.action == 'inspect':
        return {'status': 'ok', 'sheets': [{'sheet_name': s['name'],
            'nonempty_rows': sum(any(not blank(c) for c in r['cells'].values()) for r in s['rows']),
            'last_row': max((r['row'] for r in s['rows']), default=0),
            'column_ids': [column_id(i) for i in range(1, s['last_column'] + 1)],
            'preview_rows': [r for r in s['rows'] if r['row'] >= args.preview_start][:8], 'merged_ranges': s['merged_ranges']} for s in sheets],
            'next_action': 'spreadsheets_query',
            'instruction': '미리보기의 원본 행 번호로 header_start(여러 행이면 header_end)를 지정하세요. 뒤쪽 헤더는 rows가 아니라 inspect에 sheet를 지정하고 preview_start로 확인하세요. 데이터 마지막의 합계·메모는 필요한 경우 data_end로 제외하세요.'}
    sheet = sheets[0]
    indexed = {r['row']: r['cells'] for r in sheet['rows']}
    end = args.header_end or args.header_start
    if not any(indexed.get(r) for r in range(args.header_start, end + 1)):
        raise ValueError('지정한 헤더 범위에 원본 셀이 없습니다.')
    start = args.data_start or end + 1
    stop = args.data_end or max(indexed, default=0)
    if end > max(indexed, default=0) or start > max(indexed, default=0) + 1:
        raise ValueError('헤더 또는 데이터 시작 범위가 원본 마지막 행을 초과했습니다.')
    if args.data_end is not None and args.data_end > max(indexed, default=0):
        raise ValueError('data_end가 원본 마지막 행을 초과했습니다.')
    columns = []
    for n in range(1, sheet['last_column'] + 1):
        key = column_id(n); labels = []
        for r in range(args.header_start, end + 1):
            cell = indexed.get(r, {}).get(key)
            if blank(cell):
                for merge in sheet['merged_ranges']:
                    if merge['row_start'] <= r <= merge['row_end'] and column_number(merge['column_start']) <= n <= column_number(merge['column_end']):
                        cell = indexed.get(merge['row_start'], {}).get(merge['column_start']);break
            label = cell.get('display', '') if cell else ''
            if label and label not in labels:
                labels.append(label)
        columns.append({'id': key, 'header': ' / '.join(labels)})
    ids = {c['id'] for c in columns}
    requested = [f.column for f in args.filters] + [c for c in (args.column, args.first_last_column) if c]
    if any(c not in ids for c in requested):
        raise ValueError('구조 조회에 없는 열 ID입니다.')
    selected = []; uncertain = []; examined = 0
    for row in sheet['rows']:
        if not start <= row['row'] <= stop or not any(not blank(c) for c in row['cells'].values()):
            continue
        examined += 1
        checks = [matches(row['cells'].get(f.column), f) for f in args.filters]
        if False in checks:
            continue
        if None in checks:
            uncertain.append(row['row']);continue
        selected.append(row)
    base = {'status': 'incomplete' if uncertain else 'ok', 'sheet_name': sheet['name'], 'columns': columns,
        'header_start': args.header_start, 'header_end': end, 'data_start': start, 'data_end': stop,
        'examined_rows': examined, 'matched_rows': len(selected), 'uncertain_filter_rows': uncertain[:20],
        'uncertain_filter_row_count': len(uncertain), 'filters': [f.model_dump() for f in args.filters],
        'includes_hidden_rows': True, 'formula_policy': book['formula_policy'],
        'merged_data_ranges': [m for m in sheet['merged_ranges'] if m['row_end'] >= start and m['row_start'] <= stop]}
    if args.action == 'rows':
        page = selected[args.offset:args.offset + args.limit]
        base.update(rows=page, offset=args.offset, next_offset=args.offset + len(page) if args.offset + len(page) < len(selected) else None)
        return base
    values = []; invalid = []; empty = []
    if args.function != 'count':
        for row in selected:
            cell = row['cells'].get(args.column)
            if blank(cell):
                empty.append(row['row']);continue
            value = numeric(cell.get('value')) if cell.get('type') in {'numeric', 'string'} else None
            if value is None:
                invalid.append(row['row'])
            else:
                values.append(value)
    if uncertain or invalid:
        result = None;base['status'] = 'incomplete'
    elif args.function == 'count':
        result = len(selected)
    elif not values:
        result = None;base['status'] = 'no_numeric_values'
    else:
        result = {'sum': lambda: sum(values), 'mean': lambda: sum(values) / len(values),
            'min': lambda: min(values), 'max': lambda: max(values)}[args.function]()
        result = int(result) if result == result.to_integral_value() else float(result)
    base.update(function=args.function, column=args.column, result=result, numeric_rows=len(values),
        blank_value_row_count=len(empty), invalid_value_row_count=len(invalid), invalid_value_rows=invalid[:20])
    if empty and base['status'] == 'ok':
        base['status'] = 'ok_with_blank_exclusions'
    if args.first_last_column:
        base['first'] = selected[0] if selected else None
        base['last'] = selected[-1] if selected else None
        for key in ('first', 'last'):
            if base[key]:
                row = base[key];base[key] = {'row': row['row'], 'cell': row['cells'].get(args.first_last_column)}
    if base['merged_data_ranges']:
        base.update(status='merged_data_requires_range_selection', result=None,
                    message='데이터 범위에 병합 셀이 있습니다. 데이터 범위를 명확히 지정하거나 rows로 원문을 확인하세요. 병합 값을 복제해 집계하지 않습니다.')
    return base
