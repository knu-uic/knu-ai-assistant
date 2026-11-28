"""Lossless source boundaries shared by interactive reads and durable review.

Only top-level canonical table rows are split. Nested tables remain inside their
owning row. Context carries original coordinates, never fabricated table cells.
"""
from office_engine.blocks import answer_text, table_row_html

PROJECTION_VERSION = 'table-rows-v1'


def units(block):
    value = answer_text(block)
    table = block.get('table')
    if not table or not table.get('rows'):
        return [(0, len(value), None)] if value else []
    rows = [table_row_html(table, row, images=True) for row in range(table['rows'])]
    # Prefix includes table/caption; suffix belongs to the final row. Concatenating
    # all slices reproduces the exact existing answer projection byte for byte.
    position = len(value) - sum(map(len, rows)) - len('</table>')
    result = []
    for row, html in enumerate(rows):
        start = 0 if row == 0 else position
        position += len(html)
        end = len(value) if row == len(rows)-1 else position
        result.append((start, end, row+1))
    return result


def table_context(block, first, last):
    table = block['table']
    def location(cell):
        return {'row':cell['row']+1, 'column':cell['column']+1,
                'rowspan':cell.get('rowspan',1), 'colspan':cell.get('colspan',1),
                'text':cell.get('text','')}
    return {'block_id':block['id'], 'row_start':first, 'row_end':last,
            'total_rows':table['rows'], 'total_columns':table.get('cols'),
            'coordinate_basis':'original_table_1_based',
            'header_cells':[location(c) for c in table['cells'] if c.get('header') and c['row'] < first-1],
            'continuing_merged_cells':[location(c) for c in table['cells']
                if c['row'] < first-1 < c['row']+c.get('rowspan',1)],
            'context_is':'original_cells_for_orientation_not_additional_source_coverage'}


def review_projection(document):
    text=''; ranges=[]; locations=[]
    for block_index, block in enumerate(document['blocks'],1):
        value=answer_text(block)
        if not value: continue
        prefix='\n\n' if text else ''
        previous_end=len(text)
        base=previous_end+len(prefix)
        text+=prefix+value
        for start,end,row in units(block):
            ranges.append((previous_end if start==0 else base+start,base+end))
            locations.append({'block':block,'source_block':block_index,'row':row})
    return text,ranges,locations
