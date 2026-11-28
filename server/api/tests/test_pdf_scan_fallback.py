"""MinerU OCR is independent of the semantic figure VLM toggle."""
import io
import json
import hashlib
from pathlib import Path
from unittest.mock import Mock

import pymupdf
import pytest
from bs4 import BeautifulSoup
from extractors import attachments, pdf_document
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


def forbid_vlm(*args,**kwargs):
    pytest.fail('Text/table extraction must never call a VLM')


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


def test_only_picture_crop_reaches_vlm_and_html_spans_survive(monkeypatch,tmp_path):
    from embedding.search_inputs import projections
    monkeypatch.setattr(pdf_engine,'extract_page',lambda *a,**k:content_with_picture())
    seen=[]
    def vlm(data,mime,prompt,**kwargs):
        with __import__('PIL.Image',fromlist=['open']).open(io.BytesIO(data)) as image:seen.append(image.size)
        assert '2026 3 4' not in prompt
        assert kwargs['output_schema']['additionalProperties'] is False
        return json.dumps({'kind':'diagram','include':True,'ocrText':'','description':'generated relationship','contextMatch':'supports'})
    result=pdf_document.analyze_pdf(pdf_bytes(),'source.pdf',assets_root=tmp_path,vlm=vlm,visual_enabled=True)
    soup=BeautifulSoup(result['text'],'html.parser')
    assert seen==[(400,280)]
    assert soup.select_one('[rowspan]')['rowspan']=='2'
    assert soup.select_one('[colspan]')['colspan']=='2'
    assert soup.description.get_text()=='generated relationship'
    assert len(result['derived_assets'])==1
    assert Path(result['derived_assets'][0]['storage_path']).is_file()
    embedding='\n'.join(p['embedding_text'] for p in projections(result['text']))
    assert '<ocr>' not in embedding and '<table>' not in embedding
    assert "'quote'" in embedding and '<stdio.h>' in embedding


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




def test_picture_is_saved_without_generation_when_vlm_is_disabled(monkeypatch,tmp_path):
    monkeypatch.setattr(pdf_engine,'extract_page',lambda *a,**k:content_with_picture())
    result=pdf_document.analyze_pdf(pdf_bytes(),'source.pdf',assets_root=tmp_path,
        vlm=forbid_vlm,visual_enabled=False)
    assert len(result['figures'])==len(result['derived_assets'])==1
    assert result['pages'][0]['metrics']['vlm_calls']==0
    assert result['figures'][0]['analysis']['status']=='not_requested'
    assert result['pages'][0]['figure_count']==1


def test_figure_cache_restores_asset_without_generating_again(monkeypatch,tmp_path):
    monkeypatch.setattr(pdf_engine,'extract_page',lambda *a,**k:content_with_picture())
    model=Mock(return_value=json.dumps({'kind':'diagram','include':True,'ocrText':'','description':'relationship','contextMatch':'supports'}))
    data=pdf_bytes()
    first=pdf_document.analyze_pdf(data,'source.pdf',assets_root=tmp_path,vlm=model,visual_enabled=True)
    asset=Path(first['derived_assets'][0]['storage_path']);original=asset.read_bytes();asset.unlink()
    second=pdf_document.analyze_pdf(data,'source.pdf',assets_root=tmp_path,vlm=model,visual_enabled=True)
    assert model.call_count==1
    assert second['pages'][0]['metrics']['vlm_calls']==0
    assert asset.read_bytes()==original
    assert second['figures'][0]['analysis']['cacheReused']


def test_invalid_figure_keeps_source_and_requires_review(monkeypatch,tmp_path):
    monkeypatch.setattr(pdf_engine,'extract_page',lambda *a,**k:content_with_picture())
    result=pdf_document.analyze_pdf(pdf_bytes(),'source.pdf',assets_root=tmp_path,
        vlm=lambda *a,**k:json.dumps({'kind':'code','include':True,'ocrText':'','description':'','contextMatch':'uncertain'}),
        visual_enabled=True,use_cache=False)
    assert result['requiresReview'] and result['pages'][0]['status']=='needs_review'
    assert 'source' in result['text'] and '<table>' in result['text']
    assert not result['figures'] and '<description>' not in result['text']


def test_decorative_figure_is_excluded_without_removing_source(monkeypatch,tmp_path):
    monkeypatch.setattr(pdf_engine,'extract_page',lambda *a,**k:content_with_picture())
    result=pdf_document.analyze_pdf(pdf_bytes(),'source.pdf',assets_root=tmp_path,
        vlm=lambda *a,**k:json.dumps({'kind':'other','include':False,'ocrText':'','description':'','contextMatch':'uncertain'}),
        visual_enabled=True,use_cache=False)
    assert not result['requiresReview'] and not result['figures']
    assert 'source' in result['text'] and '<table>' in result['text']
