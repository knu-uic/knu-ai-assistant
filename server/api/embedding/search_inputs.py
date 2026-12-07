"""Verbatim search projections; stored source chunks are never rewritten."""
from __future__ import annotations

import hashlib
import html
import json
import re

from bs4 import BeautifulSoup

# A transport batch contains independent vectors, not one concatenated input.
# Bound response size and inference time when a sheet has thousands of rows.
EMBEDDING_REQUEST_ITEMS = 64

def _visible_json(text):
    """Native document JSON stays in the source, not in the semantic input."""
    start = text.find('{')
    if start < 0:
        return text
    try:
        value = json.loads(text[start:])
    except ValueError:
        return text
    found = []
    def walk(v):
        if isinstance(v, dict):
            for k, child in v.items():
                if k in {'text', 'ocrText', 'searchText', 'description', 'markdown'} and isinstance(child, str):
                    if child.strip() and child not in found:
                        found.append(child)
                elif isinstance(child, (dict, list)):
                    walk(child)
        elif isinstance(v, list):
            for child in v:
                walk(child)
    walk(value)
    return text[:start] + '\n'.join(found) if found else text


def _table_soup(text):
    # Markdown's delimiter row explicitly identifies its preceding header.
    # Conversion is a search view only; original Markdown stays in the parent.
    lines = text.splitlines(keepends=True)
    output, i, fenced = [], 0, False
    def cells(line):
        return [v.strip().replace('\\|', '|') for v in re.split(r'(?<!\\)\|', line.strip().strip('|'))]
    while i < len(lines):
        if lines[i].lstrip().startswith(('```','~~~')):
            fenced = not fenced
        if not fenced and i + 1 < len(lines) and '|' in lines[i]:
            divider = cells(lines[i+1])
            if divider and all(re.fullmatch(r':?-{3,}:?', v.strip()) for v in divider):
                rows = [cells(lines[i])]; i += 2
                while i < len(lines) and '|' in lines[i] and lines[i].strip():
                    rows.append(cells(lines[i])); i += 1
                output.append('<table>' + ''.join('<tr>' + ''.join(
                    f'<{tag}>'+html.escape(value)+f'</{tag}>' for value in row) + '</tr>'
                    for tag,row in [('th',rows[0])] + [('td',r) for r in rows[1:]]) + '</table>\n')
                continue
        output.append(lines[i]); i += 1
    return BeautifulSoup(''.join(output), 'html.parser')

def _own_text(cell, table):
    """Text owned by this table only; nested table rows have their own views."""
    return ' '.join(str(t).strip() for t in cell.find_all(string=True)
                    if t.find_parent('table') is table and str(t).strip())


class _TableGrid(list):
    """Expanded values plus source-cell identities; equal text is not identity."""
    def __init__(self, values, owners):
        super().__init__(values)
        self.owners = owners


def _grid(table):
    rows = [r for r in table.find_all('tr') if r.find_parent('table') is table]
    grid, owners, pending = [], [], {}
    for index, row in enumerate(rows):
        active = {col: (val, owner) for col, (until, val, owner) in pending.items() if until > index}
        values = {col: val for col, (val, _) in active.items()}
        cell_ids = {col: owner for col, (_, owner) in active.items()}
        col = 0
        for cell in row.find_all(['td', 'th'], recursive=False):
            while any(c in values for c in range(col, col + max(1, int(cell.get("colspan") or 1)))):
                col += 1
            width = max(1, int(cell.get('colspan') or 1))
            height = max(1, int(cell.get('rowspan') or 1))
            if width > 10000:
                raise ValueError('Table column span is too large')
            text = _own_text(cell, table)
            owner = (index, col)
            for c in range(col, col + width):
                values[c] = text
                cell_ids[c] = owner
                if height > 1:
                    pending[c] = (index + height, text, owner)
            col += width
        grid.append([values.get(i, '') for i in range(max(values, default=-1) + 1)])
        owners.append([cell_ids.get(i) for i in range(max(values, default=-1) + 1)])
    width = max(map(len, grid), default=0)
    return _TableGrid([row + [''] * (width - len(row)) for row in grid],
                      [row + [None] * (width - len(row)) for row in owners])


def _row_cells(grid, index):
    """Collapse only horizontal slots belonging to the same original cell.

    Rowspan values intentionally recur in each data row, so each row remains
    independently searchable. Separate cells with equal values stay separate.
    """
    column = 0
    owners = getattr(grid, 'owners', None)
    while column < len(grid[index]):
        owner = owners[index][column] if owners else (index, column)
        end = column + 1
        while owner is not None and end < len(grid[index]) and owners and owners[index][end] == owner:
            end += 1
        yield column, end, owner, grid[index][column]
        column = end


def _positional_row(grid, index):
    return ' | '.join(value for _, _, _, value in _row_cells(grid, index))


def _render_rows(grid, indices):
    """Preserve cell spans in row windows; clip rowspan to visible rows."""
    owners = getattr(grid, 'owners', None)
    emitted, rows = set(), []
    for offset, index in enumerate(indices):
        cells = []
        for start, end, owner, value in _row_cells(grid, index):
            if owner is not None and owner in emitted:
                continue
            height = 1
            if owner is not None:
                emitted.add(owner)
                for next_index in indices[offset+1:]:
                    if owners and owners[next_index][start] == owner:
                        height += 1
                    else:
                        break
            attrs = (f' rowspan="{height}"' if height > 1 else '') + (f' colspan="{end-start}"' if end-start > 1 else '')
            cells.append('<td'+attrs+'>'+html.escape(value)+'</td>')
        rows.append('<tr>'+''.join(cells)+'</tr>')
    return ''.join(rows)


def _headers(table, grid, *, cell_ids=None):
    rows = [r for r in table.find_all('tr') if r.find_parent('table') is table]
    # Only a leading column-header band qualifies. A tbody <th scope="row">
    # must not turn every data row into a column header.
    explicit = []
    for i, row in enumerate(rows):
        cells = row.find_all(['td', 'th'], recursive=False)
        thead = row.find_parent('thead')
        if cells and ((thead is not None and thead.find_parent('table') is table) or all(
                c.name == 'th' and c.get('scope') != 'row' for c in cells)):
            explicit.append(i)
        else:
            break
    if explicit:
        owners = getattr(grid, 'owners', cell_ids)
        if owners is None:
            owners = _grid(table).owners
        labels = []
        for col in range(len(grid[0])):
            seen, values = set(), []
            for i in explicit:
                owner = owners[i][col]
                if grid[i][col] and owner not in seen:
                    seen.add(owner)
                    values.append(grid[i][col])
            labels.append(' / '.join(values))
        return explicit, labels, 'explicit_header'
    # A single full-width title may precede a simple header. Never classify
    # the next *data* row as context just because it is the second source row.
    leading = [i for i, row in enumerate(grid) if any(row)]
    context = []
    if not leading:
        return [], [], 'unresolved'
    candidate = leading[0]
    cells = rows[candidate].find_all(['td', 'th'], recursive=False)
    if (len(cells) == 1 and int(cells[0].get('colspan') or 1) == len(grid[0])
            and int(cells[0].get('rowspan') or 1) == 1 and len(leading) > 1):
        context.append(candidate)
        candidate = leading[1]
        cells = rows[candidate].find_all(['td', 'th'], recursive=False)
    labels = grid[candidate]
    simple = (len(labels) > 1 and len(cells) == len(labels)
              and all(int(c.get('rowspan') or 1) == int(c.get('colspan') or 1) == 1 for c in cells)
              and all(labels) and len(set(labels)) == len(labels)
              and all(re.search(r'[^\W\d_]', label, re.UNICODE) for label in labels))
    if simple:
        return context + [candidate], labels, 'leading_source_row_candidate'
    # Forms, numeric rows and ambiguous merged header bands retain positional
    # text. Do not invent semantic column names from them.
    return context, [], 'unresolved'


def _prefix(text, table, attachment_name):
    # Use the actual preceding text of this table, not another table's caption.
    before = []
    for sibling in table.previous_siblings:
        if getattr(sibling, 'name', None) == 'table':
            break
        before.append(sibling.get_text(' ', strip=True) if hasattr(sibling, 'get_text') else str(sibling))
    return '\n'.join(v for v in (attachment_name, ''.join(reversed(before)).strip()) if v)


def _table_context(text, table, attachment_name):
    root = table
    while root.find_parent('table') is not None:
        root = root.find_parent('table')
    prefix = _prefix(text, root, attachment_name)
    # Include enclosing form labels without copying other nested tables' data.
    labels, child = [], table
    while (parent := child.find_parent('table')) is not None:
        row = child.find_parent('tr')
        if row is not None:
            rows = [r for r in parent.find_all('tr') if r.find_parent('table') is parent]
            index = next(i for i, r in enumerate(rows) if r is row)
            # Parent labels can themselves span several form rows.
            labels.append(' | '.join(v for _, _, _, v in _row_cells(_grid(parent), index) if v))
        child = parent
    caption = table.find('caption', recursive=False)
    caption_text = caption.get_text(' ', strip=True) if caption else ''
    return '\n'.join(v for v in [prefix, *reversed(labels), caption_text] if v)


def _table_entries(text, soup):
    """Keep existing top-level IDs; give nested children distinct local IDs."""
    digest = hashlib.sha256(text.encode()).hexdigest()[:20]
    counts, identities = {}, {}
    for table in soup.find_all('table'):
        parent = table.find_parent('table')
        key = id(parent) if parent is not None else None
        counts[key] = counts.get(key, 0) + 1
        parent_id = identities.get(key)
        identity = f'{parent_id}.{counts[key]}' if parent_id else f'{digest}-{counts[key]}'
        identities[id(table)] = identity
        yield table, identity, parent_id

def _unit(prefix, table_id, grid, context_rows, start, end, original, labels=None, header_basis=None, *, compact=False):
    # Header inference never invents names: explicit headers, otherwise the
    # leading nonempty source rows are repeated as source context.
    context_indices = [i for i in context_rows if not start <= i < end]
    labels = labels or []
    text = prefix + '\n' + '\n'.join(_positional_row(grid, i) for i in context_indices)
    for row_index in range(start, end):
        if row_index in context_rows:
            text += '\n' + _positional_row(grid, row_index)
            continue
        if labels:
            fields = []
            for first, last, _, value in _row_cells(grid, row_index):
                names = ' / '.join(label for label in labels[first:last] if label)
                if names and last-first > 1:
                    names += ' [병합 셀]'
                fields.append(f'{names}: {value}' if names else value)
            text += '\n' + '; '.join(fields)
        else:
            text += '\n' + _positional_row(grid, row_index)
    return {'embedding_text': text, 'content': original if not compact and start == 0 and end == len(grid) else
            prefix + '\n<table>' + _render_rows(grid, context_indices + list(range(start, end))) + '</table>',
            'source': {'table_id': table_id, 'row_start': start + 1, 'row_end': end,
                       'table_row_count': len(grid), 'row_basis': 'source_table_rows',
                       'context_rows': [i+1 for i in context_rows],
                       'header_basis':header_basis,
                       'content_scope':'full_table' if start == 0 and end == len(grid) else 'table_rows'}}


def projections(text, attachment_name=None):
    """One independently searchable data row per vector, without data overlap.

    Headers, captions and inherited merged-cell labels provide row context.
    Source row numbers and parent table identities are unchanged.
    """
    soup = _table_soup(text)
    tables = soup.find_all('table')
    if not tables:
        return [{'embedding_text': visible_text(_visible_json(text)), 'content': text, 'source': {}}]
    result = []
    for table, identity, parent_id in _table_entries(text, soup):
        grid = _grid(table)
        if not grid:
            continue
        context, labels, basis = _headers(table, grid)
        prefix = _table_context(text, table, attachment_name)
        # Each nested table has its own rows/headers. Its parent source chunk
        # remains untouched; the outer form's search view omits child data.
        original = prefix + '\n' + str(table) if table.find_parent('table') else text
        data_rows = [i for i, row in enumerate(grid) if i not in context and any(v.strip() for v in row)]
        parts = [_unit(prefix, identity, grid, context, i, i+1, original, labels, basis, compact=True)
                 for i in data_rows]
        # A heading-only table still carries useful source text. Empty layout
        # containers have no independent semantic input; their children do.
        if not parts and (context or prefix.strip()):
            parts = [_unit(prefix, identity, grid, context, 0, len(grid), original, labels, basis, compact=True)]
        for part in parts:
            part['source'].update(row_lookup_supported=table.find('table') is None,
                                  parent_table_id=parent_id,
                                  search_unit='table_row' if data_rows else 'table_context')
            result.append(part)
    if soup.find(['ocr','description']):
        for table in list(soup.find_all('table')):
            if table.parent is not None:
                table.decompose()
        prose = visible_text(str(soup))
        if prose.strip():
            result.append({'embedding_text':prose,'content':text,'source':{'search_unit':'text'}})
    return result


def visible_text(text):
    """Embedding projection only: keep source bytes and provenance unchanged."""
    if not re.search(r'</?(?:ocr|description|figure|page|slide|table|p|div|br|h[1-6])\b',text,re.I):
        return text
    soup = BeautifulSoup(text,'html.parser')
    for tag in list(soup.find_all(['script','style','img'])):
        tag.decompose()
    return soup.get_text(separator='\n',strip=True)


def _block_projections(row):
    metadata=row[4];offset=metadata.get('content_offset',0);prefix=row[1][:offset];parts=[]
    if metadata.get('search_unit') in {'merged_paragraphs', 'slide_text'}:
        return [{'content': row[1], 'embedding_text': row[1], 'source': {'kind': 'document_blocks'}}]
    for span in metadata.get('spans',[]):
        if span.get('kind')=='table' and span.get('table_rows'):
            for number,value in enumerate(span['table_rows'],1):
                parts.append({'content':prefix+value,'embedding_text':prefix+(span.get('table_caption')+'\n' if span.get('table_caption') else '')+value,
                    'source':{'kind':'table_row','block_id':span['block_id'],'row':number,'page_start':span.get('page_start')}})
        else:
            value=row[1][offset+span['start']:offset+span['end']]
            if value.strip():parts.append({'content':prefix+value,'embedding_text':prefix+value,'source':{'kind':'document_blocks','block_id':span['block_id']}})
    return parts or [{'content':row[1],'embedding_text':row[1],'source':{'kind':'document_blocks','spans':metadata.get('spans',[])}}]


def embed_prepared(prepared, embedder, *, dimension=None):
    """Return original parents plus independently persisted search segments.

    Multiple row inputs may share one API request, but receive separate vectors.
    Rows are independent inputs; a provider rejection isolates the failing row
    without splitting that row, dropping cells or truncating source text.
    """
    plans = [_block_projections(row) if row[4].get('version')==3 else projections(row[1],row[3]) for row in prepared]
    flat = [(i, part) for i, parts in enumerate(plans) for part in parts]
    def embed(items):
        try:
            vectors = embedder.embed_documents([part['embedding_text'] for _, part in items])
            if len(vectors) != len(items) or (dimension and any(len(v) != dimension for v in vectors)):
                raise RuntimeError('Embedding batch or dimension mismatch')
            for (_, part), vector in zip(items, vectors):
                part['embedding'] = vector
        except ValueError as error:
            if not any(s in str(error).lower() for s in ('context', '한도', 'too long')):
                raise
            if len(items) > 1:
                mid = len(items)//2
                embed(items[:mid]); embed(items[mid:])
            else:
                _, part = items[0]
                part.update(embedding=None, error=str(error))
    for start in range(0, len(flat), EMBEDDING_REQUEST_ITEMS):
        embed(flat[start:start + EMBEDDING_REQUEST_ITEMS])
    result = []
    for row, parts in zip(prepared, plans):
        clean = parts
        vectors = [p['embedding'] for p in clean if p.get('embedding') is not None]
        source = {**row[4], '_search_segments':clean,
                  'embedding_status':'partial' if any(p.get('error') for p in clean) else 'complete'}
        result.append((row[0],row[1],vectors[0] if vectors else None,row[2],row[3],source))
    return result


def read_rows(text, table_id, start, end=None, attachment_name=None, *, max_chars=None):
    """Read complete rows with source header context, bounded by output budget."""
    soup = _table_soup(text)
    for table, identity, parent_id in _table_entries(text, soup):
        if identity != table_id:
            continue
        grid = _grid(table)
        end = len(grid) if end is None else end
        if not 1 <= start <= end <= len(grid):
            raise ValueError(f'행 범위는 1–{len(grid)} 안에서 지정하세요.')
        if table.find('table'):
            raise ValueError('중첩 표는 원문 전체로 읽어야 합니다.')
        context, labels, basis = _headers(table, grid)
        prefix = _table_context(text, table, attachment_name)
        original = prefix + '\n' + str(table) if table.find_parent('table') else text
        requested = _unit(prefix,identity,grid,context,start-1,end,original,labels,basis)
        if max_chars is None or len(requested['content']) <= max_chars:
            requested.update(next_row_start=end+1 if end < len(grid) else None,
                             requested_row_end=end, text_chars=len(requested['content']))
            return requested
        # The full source may contain heavy HTML formatting. Bound the read
        # view by complete rows; source serialization remains in its parent.
        selected = None
        for stop in range(start,end+1):
            part = _unit(prefix,identity,grid,context,start-1,stop,original,labels,basis,compact=True)
            if len(part['content']) > max_chars:
                break
            selected = part
        if selected is None:
            first = _unit(prefix,identity,grid,context,start-1,start,original,labels,basis,compact=True)
            first.update(content=None, required_chars=len(first['content']),
                         next_row_start=start, requested_row_end=end, text_chars=0,
                         status='row_exceeds_budget')
            return first
        stop = selected['source']['row_end']
        selected.update(next_row_start=stop+1 if stop < len(grid) else None,
                        requested_row_end=end,text_chars=len(selected['content']))
        return selected
    return None


def retry_failed_segments(dataset_id, *, api_key=''):
    """Retry only failed views, leaving source chunks and successful vectors intact."""
    from db.pool import sync_pool
    from embedding.datasets import get_dataset, record_incremental_completion
    from model import get_embeddings, local_inference_slot
    dataset = get_dataset(dataset_id)
    if not dataset:
        raise ValueError('임베딩 데이터셋을 찾을 수 없습니다.')
    target = {**dataset, 'api_key': api_key}
    with sync_pool.connection() as conn:
        rows = conn.execute('SELECT search_id,embedding_text FROM content_chunk_search WHERE embedding_dataset_id=%s AND error IS NOT NULL ORDER BY search_id', (dataset_id,)).fetchall()
    embedder = get_embeddings(target)
    completed = 0
    with local_inference_slot(dataset['provider']):
        for identity, text in rows:
            try:
                vector = embedder.embed_documents([text])[0]
                if len(vector) != dataset['dimension']:
                    raise RuntimeError('Embedding dimension mismatch')
            except ValueError as error:
                with sync_pool.connection() as conn:
                    conn.execute('UPDATE content_chunk_search SET error=%s WHERE search_id=%s', (str(error), identity))
                continue
            with sync_pool.connection() as conn:
                conn.execute('UPDATE content_chunk_search SET embedding=%s,error=NULL WHERE search_id=%s', (vector, identity))
                completed += 1
    with sync_pool.connection() as conn:
        remaining = conn.execute('SELECT count(*) FROM content_chunk_search WHERE embedding_dataset_id=%s AND error IS NOT NULL', (dataset_id,)).fetchone()[0]
        conn.execute("""UPDATE content_chunk p SET embedding=COALESCE(p.embedding,
            (SELECT s.embedding FROM content_chunk_search s WHERE s.parent_chunk_id=p.chunk_id AND s.embedding IS NOT NULL ORDER BY s.segment_idx LIMIT 1)),
            provenance=jsonb_set(p.provenance,'{embedding_status}',
                to_jsonb(CASE WHEN EXISTS (SELECT 1 FROM content_chunk_search s WHERE s.parent_chunk_id=p.chunk_id AND s.error IS NOT NULL) THEN 'partial'::text ELSE 'complete'::text END))
            WHERE embedding_dataset_id=%s""", (dataset_id,))
        record_incremental_completion(conn, dataset_id)
    return {'completed': completed, 'remaining': remaining}
