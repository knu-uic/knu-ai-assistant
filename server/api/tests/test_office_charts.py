"""Semantic chart regressions through the production LibreOffice adapter."""
from pathlib import Path
import pytest
from extractors.office import read_office
from embedding.embed import prepare_document_chunks

FIXTURES=Path(__file__).parent/'fixtures/office'


@pytest.fixture(autouse=True)
def source_chart_test_without_ocr(monkeypatch):
    monkeypatch.setattr('api.document_model.extract',lambda *_:{'blocks':[]})


@pytest.fixture(scope='module')
def office_results(tmp_path_factory):
    root=tmp_path_factory.mktemp('office-charts');cache={}
    def read(name):
        if name not in cache:
            source=FIXTURES/name
            cache[name]=read_office(source.read_bytes(),source.name,root)
        return cache[name]
    return read


def values(chart,series=0,role='val'):
    field=next(f for f in chart['series'][series]['fields'] if f['role']==role)
    return [p['value'] for level in field['levels'] for p in level['points']]


@pytest.mark.parametrize('filename', ['testMSChart-govdocs-428996.ppt','native-graph-carrier.doc','testMSChart-govdocs-428996.xls'])
def test_ms_graph_saved_values_and_position(office_results,filename):
    result=office_results(filename);assert len(result['chart_contexts'])==1
    context=result['chart_contexts'][0];chart=context['data']
    assert chart['dataStatus']=='parsed' and chart['schema']=='ms_ograph'
    assert [s['name'] for s in chart['series']]==['Tech Partners','R&D Partners','Total']
    for index,expected in enumerate([[4175,3406,3500,2470],[7614,6964,6108,5015],[11790,10370,9608,7485]]):
        assert values(chart,index,'cat')==['2002.0','2003.0','2004.0','2005.0',None]
        assert values(chart,index)==[str(float(v)) for v in expected]+[None]
    assert context['source_location']
    if filename.endswith('.ppt'):assert context['source_location']['slide_number']==1
    assert any(b.get('table') for b in result['document']['blocks']) and '7485.0' in result['text']


def test_chart_varieties_keep_their_displayed_slide(office_results):
    charts=office_results('37625.ppt')['chart_contexts']
    assert [c['data']['chartType'] for c in charts]==['Area','Line','Scatter','Area','Pie','Line','Bar','Bar']
    assert [c['source_location']['slide_number'] for c in charts]==[4,4,6,7,13,13,14,14]
    assert all(c['dataStatus']=='parsed' for c in charts)
    assert values(charts[0]['data'],role='cat')==[str(float(year)) for year in range(1987,2000)]


def test_active_embedded_chart_selection_does_not_expand_other_sheets(office_results):
    charts=office_results('42474-2.ppt')['chart_contexts']
    assert len(charts)==14  # The embedded workbooks contain 90 charts in total.
    assert [c['source_location']['slide_number'] for c in charts]==[9,9,10,10,11,11,12,12,13,13,14,14,63,64]
    assert all(c['dataStatus']=='parsed' and c['data']['series'] for c in charts)
    assert len({(c['source_location']['slide_number'],c['source_location']['shape_path']) for c in charts})==14


def test_error_bars_and_external_saved_refs_are_preserved(office_results):
    result=office_results('bug60345_suba.ppt');charts=result['chart_contexts']
    assert len(charts)==4 and all(c['dataStatus']=='parsed' for c in charts)
    first=charts[0]['data'];assert first['title'].startswith('PBMC')
    assert [s['name'] for s in first['series'][:3]]==['EN','CP','MF']
    assert values(first,role='cat')==[' ']
    assert float(values(first)[0])==1.4462523782771937
    assert any(f.get('formulaTokens') and f['sourceType']=='chartCache' for c in charts for s in c['data']['series'] for f in s['fields'])
    errors=charts[1]['data']['auxiliarySeries']
    assert len(errors)==18 and all(a['record']=='SerAuxErrBar' for a in errors)
    assert errors[0]['parentName']=='EN' and errors[0]['ebsrc']==4
    assert errors[0]['fields'][0]['levels'][0]['points'][0]['value']=='0.86'
    assert 'SerAuxErrBar:' in result['text']


def test_trendline_is_metadata_not_an_observation_series(office_results):
    chart=office_results('42520.ppt')['chart_contexts'][0]['data']
    assert chart['dataStatus']=='parsed' and len(chart['series'])==1
    trend=chart['auxiliarySeries'][0]
    assert trend['record']=='SerAuxTrend' and trend['parentSeries']==1
    assert trend['regt']==0 and trend['ordUser']==1 and trend['numIntercept'] is None


def test_odf_chart_is_read_by_the_same_native_model(office_results):
    context=office_results('odf-chart.ppt')['chart_contexts'][0];chart=context['data']
    assert context['source_location']['slide_number']==1
    assert chart['dataStatus']=='parsed'
    assert [s['name'] for s in chart['series']]==['Column 1','Column 2','Column 3']
    assert values(chart,role='cat')==['Row 1','Row 2','Row 3','Row 4']
    assert list(map(float,values(chart)))==[9.1,2.4,3.1,4.3]


def test_writer_chart_keeps_its_inline_position(office_results):
    result=office_results('testWORD_2006ml.doc');chart=result['chart_contexts'][0]['data']
    assert chart['title']=='This is the chart title'
    assert [s['name'] for s in chart['series']]==['Series 1','Series 2','Series 3']
    assert list(map(float,values(chart)))==[4.3,2.5,3.5,4.5]
    blocks=result['document']['blocks']
    assert next(i for i,b in enumerate(blocks) if 'This is          10 spaces' in b['text'])<next(i for i,b in enumerate(blocks) if b.get('chart_context'))<max(i for i,b in enumerate(blocks) if 'Table1 Caption' in b['text'])
    assert 'This is the Author' in result['text'] and 'This is an engaging title page' in result['text']


@pytest.mark.parametrize('filename,expected',[
    ('ppt_with_embeded.ppt',['I am document 1','I am document 2','This is the 1st file','This is the 2nd file']),
    ('word_with_embeded.doc',['Another excel file','Test excel file','This is the 1st file','I am document 1']),
    ('testPPT_oleWorkbook.ppt',['MFL']),
    ('word_with_embeded_ooxml.doc',['The quick brown fox jumps over the lazy dog','The Alfresco logo']),
])
def test_embedded_documents_stay_readable(office_results,filename,expected):
    result=office_results(filename)
    assert result['chart_contexts']==[]
    for value in expected:assert value in result['text']
    if filename in {'ppt_with_embeded.ppt','word_with_embeded.doc'}:assert result['figures']==[]


def test_chart_blocks_remain_atomic_with_provenance(office_results):
    result=office_results('bug60345_suba.ppt')
    chunks=prepare_document_chunks('','',[{'name':'bug60345_suba.ppt','document':result['document']}],chunk_size=80,chunk_overlap=20,include_provenance=True)
    spans=[s for c in chunks for s in c[4]['spans'] if s.get('chart_context')]
    locations={str(s['source_location']) for s in spans}
    assert locations=={str(c['source_location']) for c in result['chart_contexts']}
    assert len({b['chart_context']['id'] for b in result['document']['blocks'] if b.get('chart_context')})==4
    assert any('SerAuxErrBar:' in c[1] and '0.86' in c[1] for c in chunks)
