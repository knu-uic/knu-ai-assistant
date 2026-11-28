import struct
import pytest
from office_engine.biff import parse_biff_chart
from office_engine.document import chart_tables
from office_engine.blocks import table_text,normalize_table

def office_chart_text(chart):return '\n'.join(table_text(normalize_table(table)) for table in chart_tables(chart))


def rec(sid, raw=b''):
    return struct.pack('<HH',sid,len(raw))+raw


def chart(*,scatter=False,missing=False,duplicate=False,truncated=False):
    b=rec(0x809,struct.pack('<HH',0x600,0x20))+rec(0x1002)+rec(0x1033)
    b+=rec(0x1003,struct.pack('<6H',3,1,2,2,1,0))+rec(0x1033)
    for ident in (0,1,2,3):b+=rec(0x1051,struct.pack('<BBHHH',ident,1,0,0,0))
    b+=rec(0x1045,b'\0\0')+rec(0x1034)
    b+=rec(0x1014)+rec(0x1033)+rec(0x101b if scatter else 0x101a)+rec(0x1034)+rec(0x1034)
    b+=rec(0x1065,struct.pack('<H',2))
    for row,value in enumerate([7.0,8.0] if scatter else ['A','B']):
        raw=struct.pack('<HHH',row,0,0)
        b+=rec(0x203,raw+struct.pack('<d',value)) if scatter else rec(0x204,raw+struct.pack('<HB',len(value),0)+value.encode())
    b+=rec(0x1065,struct.pack('<H',1))
    for row,value in enumerate([1.5,2.5]):
        if missing and row==1:continue
        cell=rec(0x203,struct.pack('<HHHd',row,0,0,value));b+=cell
        if duplicate and row==0:b+=cell
    b+=rec(0xa)
    return b[:-1] if truncated else b


def test_saved_cache_has_primary_values_without_cell_formula_or_network():
    parsed=parse_biff_chart(chart())
    assert parsed['dataStatus']=='parsed' and parsed['chartType']=='Area'
    cat,val=parsed['series'][0]['fields']
    assert [p['value'] for p in cat['levels'][0]['points']]==['A','B']
    assert [p['value'] for p in val['levels'][0]['points']]==['1.5','2.5']
    assert 'A; 1.5' in office_chart_text(parsed)


def test_ms_xls_scatter_brai_1_is_x_and_brai_2_is_y():
    parsed=parse_biff_chart(chart(scatter=True))
    y,x=parsed['series'][0]['fields']
    assert y['role']=='yVal' and x['role']=='xVal'
    assert [p['value'] for p in x['levels'][0]['points']]==['1.5','2.5']
    assert [p['value'] for p in y['levels'][0]['points']]==['7.0','8.0']


@pytest.mark.parametrize('kwargs',[{'missing':True},{'duplicate':True},{'truncated':True}])
def test_missing_duplicate_or_truncated_cache_is_not_success(kwargs):
    parsed=parse_biff_chart(chart(**kwargs))
    assert parsed['dataStatus']!='parsed' and parsed['issues']
    if kwargs.get('missing'):
        p=parsed['series'][0]['fields'][1]['levels'][0]['points'][1]
        assert p['value'] is None and p['cellState']=='unavailable'


def test_custom_error_bars_keep_parent_and_native_cache_values_separate():
    raw=chart()
    group=rec(0x1014)
    auxiliary=rec(0x1003,struct.pack('<6H',3,1,2,2,1,0))+rec(0x1033)
    auxiliary+=rec(0x104a,struct.pack('<H',1))
    auxiliary+=rec(0x1051,struct.pack('<BBHHH',1,1,0,0,0))
    auxiliary+=rec(0x105b,struct.pack('<BBBBdH',3,4,1,1,0.,2))+rec(0x1034)
    raw=raw.replace(group,auxiliary+group,1)
    cache=rec(0x1065,struct.pack('<H',1))
    cells=b''.join(rec(0x203,struct.pack('<HHHd',row,1,0,value)) for row,value in enumerate([.4,.8]))
    raw=raw.replace(cache,cache+cells,1)
    parsed=parse_biff_chart(raw)
    assert parsed['dataStatus']=='parsed' and len(parsed['series'])==1
    error=parsed['auxiliarySeries'][0]
    assert error['record']=='SerAuxErrBar' and error['parentSeries']==1
    points=error['fields'][0]['levels'][0]['points']
    assert [p['value'] for p in points]==['0.4','0.8']
    assert points[0]['sourceCache']=={'id':1,'row':0,'column':1}
    assert 'errorBar; 0.4; 0.8' in office_chart_text(parsed)
    assert 'bytes' not in error
    broken=raw.replace(cells,b'',1)
    assert parse_biff_chart(broken)['dataStatus']=='partial'
