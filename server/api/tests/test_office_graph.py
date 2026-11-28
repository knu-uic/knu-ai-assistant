"""Check native Graph values, reference orientation and corrupt input handling."""
import struct
from pathlib import Path
import pytest
from office_engine.graph import parse_graph
from office_engine.document import chart_tables
from office_engine.blocks import table_text,normalize_table

def office_chart_text(chart):return '\n'.join(table_text(normalize_table(table)) for table in chart_tables(chart))


def rec(sid, data=b""):
    return struct.pack("<HH", sid, len(data)) + data


def text(value):
    return bytes([len(value), 1]) + value.encode("utf-16-le")


def graph(rows=True, count=2, bad_reference=False, excluded=False):
    cells = [(0,1,'2022'), (0,2,'2023'), (1,0,'Milk'), (1,1,4.3), (1,2,2.5)]
    if not rows:
        cells = [(c,r,v) for r,c,v in cells]
    data = rec(0x0809,struct.pack('<HH',0x0680,5)) + rec(0x0809,struct.pack('<HH',0x0680,0x8000))
    data += rec(0x1052) + rec(0x1033)
    data += rec(0x1053,struct.pack('<HH',0,2 if rows else 3) if not excluded else b'')
    data += rec(0x1054,struct.pack('<HH',0,3 if rows else 2))
    data += rec(0x1055,bytes([int(rows)])+b'\0'*4+b'\1')
    for r,c,v in cells:
        prefix = struct.pack('<HHBH',r,c,0,0)
        data += rec(4,prefix+text(v)) if isinstance(v,str) else rec(3,prefix+struct.pack('<d',v))
    data += rec(0x1034) + rec(0x1002)
    data += rec(0x1003,struct.pack('<6H',3,1,count,count,1,0))+rec(0x1033)
    for ident,rc in ((0,1),(1,1),(2,0),(3,0)):
        if bad_reference and ident==1:
            continue
        data += rec(0x1051,struct.pack('<BBHHH',ident,1,2,0,rc))
        if ident==0:
            data += rec(0x100D,b'\0\0'+text('Milk'))
    data += rec(0x1045,b'\0\0')+rec(0x1034)
    data += rec(0x1014)+rec(0x1033)+rec(0x101A)+rec(0x1034)+rec(0x000A)
    return data


@pytest.mark.parametrize('rows',[True,False])
def test_row_column_orientation_and_category_header_are_not_guessed(rows):
    chart=parse_graph(graph(rows))
    assert chart['dataStatus']=='parsed'
    assert chart['chartType']=='Area'
    series=chart['series'][0]
    assert series['name']=='Milk'
    cat,val=series['fields']
    assert [p['value'] for p in cat['levels'][0]['points']]==['2022','2023']
    assert [p['value'] for p in val['levels'][0]['points']]==['4.3','2.5']
    assert val['levels'][0]['points'][0]['sourceCell']==({'row':1,'column':1})
    assert '2022; 4.3' in office_chart_text(chart)
    assert 'Milk' not in [p['value'] for p in cat['levels'][0]['points']]


@pytest.mark.parametrize('data',[graph(count=3),graph(bad_reference=True),graph()[:-1],graph()+b'\0',b''])
def test_malformed_or_incomplete_graph_is_not_success(data):
    chart=parse_graph(data)
    assert chart['dataStatus']!='parsed'
    assert chart['issues']


def test_excluded_series_is_preserved_and_labelled():
    chart=parse_graph(graph(excluded=True))
    assert chart['series'][0]['visibility']=='excluded'
    assert '표시 제외: Milk' in office_chart_text(chart)


def test_nonfinite_graph_number_is_rejected():
    data=graph().replace(struct.pack('<d',4.3),struct.pack('<d',float('nan')))
    assert parse_graph(data)['dataStatus']=='unavailable'


def test_source_markup_stays_inside_native_chart_cells():
    data=graph().replace(text('Milk'),text('\n>\n|'))
    tables=chart_tables(parse_graph(data));table=normalize_table(tables[0])
    assert table['rows']==3 and table['cols']==2
    assert table['cells'][0]['text'].startswith('\n>\n|')
    assert '2023; 2.5' in table_text(table)
