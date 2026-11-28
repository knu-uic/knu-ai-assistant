"""KNU adapter contract on real Office files; no POI authoring runtime."""
from pathlib import Path
import os
import pytest
from extractors.office import read_office
from office_engine.runtime import prepare

FIXTURES=Path(__file__).parent/'fixtures/office/controls'


@pytest.fixture(scope='module',autouse=True)
def native_office():
    try:prepare()
    except RuntimeError as error:
        if os.getenv('KNU_OFFICE_NATIVE_TEST')=='1':pytest.fail(str(error))
        pytest.skip(str(error))


@pytest.mark.parametrize('suffix',['doc','docx','xls','xlsx','ppt','pptx'])
def test_native_blocks_assets_and_location(suffix,tmp_path,monkeypatch):
    source=FIXTURES/('fixture.'+suffix)
    monkeypatch.setattr('api.document_model.extract',lambda *_:{'blocks':[]})
    result=read_office(source.read_bytes(),source.name,tmp_path)
    assert result['engine']=='libreoffice-uno-v1' and result['document']['content_format']=='blocks'
    assert '51038' in result['text'] and any(b.get('table') for b in result['document']['blocks'])
    assert len(result['figures'])==1
    assert any(a['kind']=='attachment_rendered_pdf' for a in result['derived_assets'])
    if suffix.startswith('ppt'):
        assert result['document']['slide_count']==3 and 'page_count' not in result['document']
        assert any(b['source_location'].get('slide_number')==2 for b in result['document']['blocks'] if b.get('source_location'))
        assert '공지를 수집' in result['text'] or '공지 수집' in result['text']
        connections=[b['source_location']['diagram_connection'] for b in result['document']['blocks'] if b.get('kind')=='connection']
        assert len({tuple(c['connector_paths']) for c in connections})==2
        assert all(c['symbol']=='—' for c in connections if not c['start_marker'] and not c['end_marker'])
    elif suffix.startswith('doc'):
        assert result['document']['page_count']==1 and result['document']['page_basis']=='libreoffice_layout'
        assert any(c.get('rowspan')==2 for b in result['document']['blocks'] for c in (b.get('table') or {}).get('cells',[]))


def test_picture_overlay_uses_the_composed_slide_region(tmp_path,monkeypatch):
    monkeypatch.setattr('api.document_model.extract',lambda *_:{'blocks':[]})
    source=FIXTURES/'fixture.pptx';result=read_office(source.read_bytes(),source.name,tmp_path)
    figure=result['figures'][0]
    assert figure['matchMethod']=='libreoffice_composed_region'
    assert Path(figure['storagePath']).is_file() and figure['composedObjects']>=2




def test_failed_embedded_ocr_is_not_saved_as_success(tmp_path,monkeypatch):
    source=FIXTURES/'fixture.pptx'
    def failed(*args):raise RuntimeError('OCR failure')
    monkeypatch.setattr('api.document_model.extract',failed)
    with pytest.raises(RuntimeError,match='OCR failure'):read_office(source.read_bytes(),source.name,tmp_path)
