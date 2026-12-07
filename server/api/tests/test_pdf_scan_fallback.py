"""MinerU OCR is independent of the semantic figure VLM toggle."""
import io
import json
from pathlib import Path

import pymupdf
import pytest
from extractors import pdf_document
from parsers import pdf_engine


def pdf_bytes(*, scan=False, stale_ocr=False, pages=1):
    with pymupdf.open() as source:
        page=source.new_page(width=500,height=300)
        page.insert_text((40,90),'READABLE SOURCE COURSE',fontsize=22)
        page.insert_text((40,140),'2026 curriculum credits 3',fontsize=20)
        if scan:
            raster=page.get_pixmap(matrix=pymupdf.Matrix(2,2),alpha=False)
            with pymupdf.open() as output:
                target=output.new_page(width=500,height=300)
                target.insert_image(target.rect,pixmap=raster)
                if stale_ocr:target.insert_text((30,25),'OLD CORRUPT OCR LAYER',render_mode=3)
                return output.tobytes()
        for _ in range(pages-1):source.new_page()
        return source.tobytes()


@pytest.fixture(autouse=True)
def isolated_recognition(monkeypatch):
    from api import document_model
    monkeypatch.setattr(document_model,'extract',lambda *_a,**_k:{
        'blocks':[{'type':'text','bbox':[.05,.1,.9,.8], 'content':'READABLE SOURCE COURSE\n2026 curriculum credits 3'}],
        'metrics':{'seconds':.01,'recognition_calls':2,'generated_tokens':15}})








def content_with_picture():
    table='<table><tr><th colspan="2">Semester</th></tr><tr><td rowspan="2">2026</td><td>3</td></tr><tr><td>4</td></tr></table>'
    return {'blank':False,'errors':[],'width':500,'height':300,
        'metrics':{'ocr_calls':0,'ocr_seconds':0,'vlm_calls':0},'extraction_method':'pdf_native',
        'tables':[{'html':table}], 'blocks':[
            {'kind':'text','text':"source 'quote' & <stdio.h>",'bbox':[0,0,100,20]},
            {'kind':'table','html':table,'text':'2026 3 4','bbox':[0,30,200,160]},
            {'kind':'picture','bbox':[250,100,450,240]}]}


def test_native_pdf_keeps_original_text_merged_cells_and_picture(monkeypatch, tmp_path):
    monkeypatch.setattr(pdf_engine, 'extract_page', lambda *a, **k: content_with_picture())
    result = pdf_document.analyze_pdf(pdf_bytes(), 'source.pdf', assets_root=tmp_path)
    paragraph, table, picture = result['document']['blocks']
    assert paragraph['text'] == "source 'quote' & <stdio.h>"
    assert any(cell['rowspan'] == 2 for cell in table['table']['cells'])
    assert any(cell['colspan'] == 2 for cell in table['table']['cells'])
    assert picture['kind'] == 'figure' and picture['page_start'] == 1
    asset, = result['derived_assets']
    assert Path(asset['storage_path']).is_file()
    assert (asset['width'], asset['height']) == (400, 280)
    assert asset['analysis']['engine'] == 'source_image'

def test_layout_table_rectangles_use_html_cells(monkeypatch, tmp_path):
    content = content_with_picture()
    content['blocks'][1]['cells'] = [[0, 30, 200, 60], [0, 60, 100, 160]]
    monkeypatch.setattr(pdf_engine, 'extract_page', lambda *_args, **_kwargs: content)
    result = pdf_document.analyze_pdf(pdf_bytes(), 'source.pdf', assets_root=tmp_path)

    table_block = result['document']['blocks'][1]
    assert table_block['bbox'] == [0, 30, 200, 160]
    assert table_block['page_start'] == 1
    assert [(c['text'], c['rowspan'], c['colspan']) for c in table_block['table']['cells']] == [
        ('Semester', 1, 2), ('2026', 2, 1), ('3', 1, 1), ('4', 1, 1)
    ]


def test_layout_table_overlap_and_full_page_picture_never_reach_vlm(monkeypatch):
    boxes=[{'boxclass':'table','x0':10,'y0':10,'x1':490,'y1':290,
            'table':{'html':'<table><tr><td>source</td></tr></table>','row_count':1,'col_count':1}},
           {'boxclass':'picture','x0':0,'y0':0,'x1':500,'y1':300}]
    import pymupdf4llm
    monkeypatch.setattr(pymupdf4llm,'to_json',lambda *a,**kw:json.dumps({'pages':[{'width':500,'height':300,'boxes':boxes}]}))
    with pymupdf.open(stream=pdf_bytes(),filetype='pdf') as document:
        result=pdf_engine.extract_page(document,0)
    assert result['pictures'][0]['excluded']=='overlaps_table'
    assert result['metrics']['vlm_calls']==0




def test_ocr_disabled_still_saves_an_original_picture(monkeypatch, tmp_path):
    from api import document_model
    def extract(*_args, **kwargs):
        assert not kwargs['allow_ocr']
        return content_with_picture()
    monkeypatch.setattr(document_model, 'enabled', lambda: False)
    monkeypatch.setattr(pdf_engine, 'extract_page', extract)
    result = pdf_document.analyze_pdf(pdf_bytes(), 'source.pdf', assets_root=tmp_path)
    assert len(result['figures']) == len(result['derived_assets']) == 1
    assert result['pages'][0]['figure_count'] == 1


def test_original_bytes_restore_a_missing_picture_asset(monkeypatch, tmp_path):
    monkeypatch.setattr(pdf_engine, 'extract_page', lambda *a, **k: content_with_picture())
    data = pdf_bytes()
    first = pdf_document.analyze_pdf(data, 'source.pdf', assets_root=tmp_path)
    asset = Path(first['derived_assets'][0]['storage_path'])
    original = asset.read_bytes()
    asset.unlink()
    second = pdf_document.analyze_pdf(data, 'source.pdf', assets_root=tmp_path)
    assert second['derived_assets'][0]['storage_path'] == str(asset)
    assert asset.read_bytes() == original


def test_failed_picture_crop_preserves_native_text_and_requires_review(monkeypatch, tmp_path):
    def bad_crop(*_args, **_kwargs):
        raise ValueError('invalid crop')
    monkeypatch.setattr(pdf_engine, 'extract_page', lambda *a, **k: content_with_picture())
    monkeypatch.setattr(pdf_document, '_figure', bad_crop)
    result = pdf_document.analyze_pdf(pdf_bytes(), 'source.pdf', assets_root=tmp_path)
    assert result['requiresReview'] and result['pages'][0]['status'] == 'needs_review'
    assert 'source' in result['text'] and not result['figures']
    assert any(block['kind'] == 'table' for block in result['document']['blocks'])


def test_excluded_picture_keeps_source_and_records_reason(monkeypatch, tmp_path):
    detected = content_with_picture()
    detected['blocks'][-1]['excluded'] = 'overlaps_table'
    monkeypatch.setattr(pdf_engine, 'extract_page', lambda *a, **k: detected)
    result = pdf_document.analyze_pdf(pdf_bytes(), 'source.pdf', assets_root=tmp_path)
    assert not result['requiresReview'] and not result['figures']
    assert 'source' in result['text']
    assert result['pages'][0]['skippedRegions'][0]['reason'] == 'overlaps_table'
