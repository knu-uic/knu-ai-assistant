"""Independent persisted switches control inference while preserving sources."""
import io
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from unittest.mock import Mock

import pymupdf
import pytest
from fastapi.testclient import TestClient
from PIL import Image

from api import document_model
from api.main import app
from api.runtime_settings import load_settings, save_settings, update_settings_section


def png():
    stream = io.BytesIO()
    Image.new('RGB', (200, 100), 'blue').save(stream, 'PNG')
    return stream.getvalue()


def set_ocr(enabled):
    return update_settings_section('document_analysis', {'enabled': enabled})


@pytest.mark.parametrize('ocr,reranker', [(False, False), (False, True), (True, False), (True, True)])
def test_switches_are_independent_and_persisted(ocr, reranker):
    settings = load_settings()
    update_settings_section('reranker', {'enabled': reranker})
    set_ocr(ocr)
    current = load_settings()
    assert current['reranker']['enabled'] is reranker
    assert current['document_analysis']['enabled'] is ocr
    assert current['embedding'] == settings['embedding']
    assert current['refine'] == settings['refine']


def test_parallel_switches_do_not_overwrite_one_another():
    with ThreadPoolExecutor(max_workers=2) as pool:
        futures = [pool.submit(update_settings_section, name, {'enabled': False})
                   for name in ('reranker', 'document_analysis')]
        for future in futures:
            future.result()
    assert not load_settings()['reranker']['enabled']
    assert not document_model.enabled()


def test_ocr_is_enabled_by_default_for_existing_settings():
    assert save_settings({'document_analysis': {'backend': 'managed'}})['document_analysis']['enabled']


def test_admin_switch_roundtrip_and_validation(monkeypatch):
    monkeypatch.setenv('KNU_ADMIN_TOKEN', 'test-admin')
    headers = {'Authorization': 'Bearer test-admin'}
    monkeypatch.setattr(document_model.runtime, 'status', lambda: {
        'installed': True, 'supported': True, 'loaded': False})
    monkeypatch.setattr(document_model.runtime, 'model_path', lambda: Path('/test/model'))
    from retrieval import rerank
    release = Mock()
    monkeypatch.setattr(rerank, 'clear_reranker_runtime_cache', release)
    with TestClient(app) as client:
        assert client.put('/api/admin/settings/document-model', json={'enabled': False}).status_code == 401
        for value in ('false', None, 0):
            assert client.put('/api/admin/settings/document-model', headers=headers,
                              json={'enabled': value}).status_code == 422
        response = client.put('/api/admin/settings/document-model', headers=headers, json={'enabled': False})
        assert response.status_code == 200
        assert response.json()['state'] == 'disabled'
        assert load_settings()['reranker']['enabled']
        rr = load_settings()['reranker']
        response = client.put('/api/admin/settings/reranker', headers=headers, json={**rr, 'enabled': False})
        assert response.status_code == 200
        assert response.json()['effective_status'] == 'disabled'
        release.assert_called_once()
        client.put('/api/admin/settings/document-model', headers=headers, json={'enabled': True}).raise_for_status()
        assert not load_settings()['reranker']['enabled']
        assert client.get('/api/admin/settings/document-model', headers=headers).json()['state'] == 'ready'


def test_disabled_ocr_never_loads_the_model(monkeypatch):
    set_ocr(False)
    inference = Mock(side_effect=AssertionError('MinerU must not run'))
    monkeypatch.setattr(document_model.runtime, 'extract', inference)
    with pytest.raises(document_model.OcrDisabled):
        document_model.extract(Image.new('RGB', (20, 20)))
    inference.assert_not_called()
    set_ocr(True)
    monkeypatch.setattr(document_model.runtime, 'extract', lambda *_a, **_kw: {'blocks': []})
    assert document_model.extract(Image.new('RGB', (20, 20))) == {'blocks': []}


def test_disabled_image_keeps_source_page_and_no_invented_text(monkeypatch, tmp_path):
    from extractors.image_analysis import analyze_image
    from extractors.attachment_pages import read_pages
    set_ocr(False)
    monkeypatch.setenv('DOCUMENT_ASSETS_ROOT', str(tmp_path))
    monkeypatch.setattr(document_model, 'extract', Mock(side_effect=AssertionError('OCR called')))
    data = png()
    result = analyze_image(data, 'image/png', 'scan.png')
    assert result['status'] == 'skipped' and result['skipReason'] == 'ocr_disabled'
    assert result['searchText'] == '' and not result['requiresReview']
    assert Image.open(result['sourceImage']).size == (200, 100)
    pages, count = read_pages(data, 'scan.png', 1, document=result['document'])
    assert count == 1 and Image.open(io.BytesIO(pages[0]['image'])).size == (200, 100)


def test_scan_pdf_off_keeps_page_images_without_ocr(monkeypatch, tmp_path):
    from extractors.pdf_document import analyze_pdf
    from extractors.attachment_pages import read_pages
    set_ocr(False)
    monkeypatch.setattr(document_model, 'extract', Mock(side_effect=AssertionError('OCR called')))
    with pymupdf.open() as pdf:
        page = pdf.new_page(width=200, height=100)
        page.insert_image(page.rect, stream=png())
        raw = pdf.tobytes()
    result = analyze_pdf(raw, 'scan.pdf', assets_root=tmp_path)
    assert result['text'] == '' and not result['requiresReview']
    assert result['pages'][0]['route'] == 'ocr_disabled'
    assert result['pages'][0]['metrics']['ocr_calls'] == 0
    pages, count = read_pages(raw, 'scan.pdf', 1, document=result['document'])
    assert count == 1 and pages[0]['image']


@pytest.mark.parametrize('suffix', ['', '\x03'])
def test_native_text_and_merged_table_survive_with_ocr_off(monkeypatch, tmp_path, suffix):
    from extractors.pdf_document import analyze_pdf
    import pymupdf4llm
    set_ocr(False)
    monkeypatch.setattr(document_model, 'extract', Mock(side_effect=AssertionError('OCR called')))
    table = '<table><tr><td rowspan="2">Year</td><td>3</td></tr><tr><td>4</td></tr></table>'
    import json
    monkeypatch.setattr(pymupdf4llm, 'to_json', lambda *_a, **_kw: json.dumps({'pages': [{
        'width': 200, 'height': 100, 'boxes': [
            {'boxclass': 'text', 'x0': 0, 'y0': 0, 'x1': 100, 'y1': 20,
             'textlines': [{'spans': [{'text': 'Native source'+suffix, 'bbox': [0, 0, 100, 20]}]}]},
            {'boxclass': 'table', 'x0': 0, 'y0': 25, 'x1': 100, 'y1': 90,
             'table': {'html': table, 'row_count': 2, 'col_count': 2}}]}]}))
    with pymupdf.open() as pdf:
        pdf.new_page(width=200, height=100).insert_text((10, 20), 'Native source')
        raw = pdf.tobytes()
    result = analyze_pdf(raw, 'native.pdf', assets_root=tmp_path)
    assert 'Native source' in result['text'] and '3' in result['text']
    tables = [b for b in result['document']['blocks'] if b['kind'] == 'table']
    assert tables[0]['table']['cells'][0]['rowspan'] == 2
    assert result['pages'][0]['route'] == ('ocr_disabled' if suffix else 'native')


@pytest.mark.parametrize('suffix', ['pptx', 'docx', 'xlsx'])
def test_office_ocr_off_keeps_native_tables_figures_and_rendered_pages(monkeypatch, tmp_path, suffix):
    from extractors.office import read_office
    from office_engine.runtime import prepare
    prepare()
    set_ocr(False)
    monkeypatch.setattr(document_model, 'extract', Mock(side_effect=AssertionError('OCR called')))
    source = Path(__file__).parent / f'fixtures/office/controls/fixture.{suffix}'
    result = read_office(source.read_bytes(), source.name, tmp_path)
    assert '51038' in result['text']
    assert result['document']['ocr_status'] == 'disabled'
    assert any(b.get('table') for b in result['document']['blocks'])
    assert result['figures'] and Path(result['figures'][0]['storagePath']).is_file()
    assert any(a['kind'] == 'attachment_rendered_pdf' and Path(a['storage_path']).is_file()
               for a in result['derived_assets'])


def test_disabling_reranker_preserves_search_and_never_loads_model(monkeypatch):
    from retrieval import hybrid, rerank
    update_settings_section('reranker', {'enabled': False})
    monkeypatch.setattr(rerank, '_reranker_model', Mock(side_effect=AssertionError('Reranker loaded')))
    rows = [{'content_id': 1, 'content': 'one', 'vector_score': .2},
            {'content_id': 2, 'content': 'two', 'vector_score': .8}]
    ordered, method, _ = hybrid._order('question', rows)
    assert [r['content_id'] for r in ordered] == [2, 1]
    assert method == 'vector'


def test_analysis_cache_identity_changes_with_ocr_policy():
    from db.document_jobs import analysis_identity
    from extractors.attachments import pdf_extraction_identity
    set_ocr(True)
    enabled = (analysis_identity(), pdf_extraction_identity())
    set_ocr(False)
    disabled = (analysis_identity(), pdf_extraction_identity())
    assert all(a != b for a, b in zip(enabled, disabled))
