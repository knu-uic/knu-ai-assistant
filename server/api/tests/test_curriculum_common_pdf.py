"""Curriculum uses the notice PDF extractor and only adds intake metadata."""
import json
from pathlib import Path
import pytest
from extractors import attachments
from office_engine.blocks import build, table_from_html
from parsers import curriculum
from crawlers.methods.curriculum_page import CurriculumCrawler,CurriculumConfig


def test_notice_and_curriculum_call_same_pdf_entry(monkeypatch,tmp_path):
    source=tmp_path/'source.pdf';source.write_bytes(b'pdf');calls=[]
    table = table_from_html('<table><tr><td rowspan="2">전공</td><td>3</td></tr><tr><td>2</td></tr></table>')
    document = build([
        {'kind':'text','text':'2026학년도 입학자 적용','page_start':1},
        {'kind':'table','table':table,'page_start':1},
    ], filename='source.pdf', page_count=1, extraction_engine='pymupdf4llm')
    def extract(data,name,**kwargs):
        calls.append((data,name))
        return document['text'], {'document':document,'raw_bytes':data,'extracted_text':document['text']}
    monkeypatch.setattr(attachments,'extract_pdf_bytes',extract)
    monkeypatch.setattr(curriculum,'extract_pdf_bytes',extract)
    monkeypatch.setattr(attachments,'_download',lambda *_:b'pdf')
    _,asset=attachments.attachment_to_text({'filename':'source.pdf','download_url':'https://example.test/source.pdf'},None)
    parsed=curriculum.parse(source)
    assert calls==[(b'pdf','source.pdf')]*2
    page=parsed['years'][0]
    assert asset['extracted_text'].split() == page['markdown'].split()
    assert page['page_number']==1 and page['admission_year_start']==2026
    assert page['table_representations'][0]['cells'][0]['rowspan']==2
    assert parsed['source_asset']['extracted_text']==asset['extracted_text']
    json.dumps(parsed) # No duplicate binary payloads enter the parse cache.


def test_generated_description_cannot_supply_intake(monkeypatch,tmp_path):
    path=tmp_path/'scan.pdf';path.write_bytes(b'pdf')
    document = build([
        {'kind':'text','text':'적용연도 언급 없음','page_start':1},
        {'kind':'text','text':'2027학년도 입학자 적용','page_start':1,'origin':'generated'},
    ], filename='scan.pdf', page_count=1, extraction_engine='mineru')
    monkeypatch.setattr(curriculum,'extract_pdf_bytes',lambda *_:(document['text'],{'document':document}))
    page=curriculum.parse(path)['years'][0]
    assert page['admission_year_start'] is None
    assert '2027' not in page['source_text']


@pytest.mark.parametrize('page_number,review', [(2,False), (1,True)])
def test_incomplete_or_wrong_page_indices_fail_before_replacement(monkeypatch,tmp_path,page_number,review):
    path=tmp_path/'test.pdf';path.write_bytes(b'pdf')
    document = build([{'kind':'text','text':'2026학년도 입학자 적용','page_start':page_number}], filename='test.pdf', page_count=1)
    monkeypatch.setattr(curriculum,'extract_pdf_bytes',lambda *_:(document['text'],{'document':document,'review_required':review}))
    with pytest.raises(ValueError):curriculum.parse(path)


def test_curriculum_cache_tracks_recognizer_but_not_answer_model(monkeypatch,tmp_path):
    from api import document_model
    settings={'document_analysis':{'enabled':False},'vlm':{'provider':'ollama','model':'test'}}
    monkeypatch.setattr(document_model,'load_settings',lambda:settings)
    path=tmp_path/'test.pdf';path.write_bytes(b'pdf')
    crawler=CurriculumCrawler(CurriculumConfig('test_curriculum','test','test','https://example.test','https://example.test/file.pdf','https://example.test',path))
    crawler._store_parse_cache(path,'hash',{'years':[{'document':build([], page_count=1)}]})
    assert crawler._load_parse_cache(path,'hash') is not None
    settings['document_analysis']['enabled']=True
    assert crawler._load_parse_cache(path,'hash') is None
    settings['document_analysis']['enabled']=False
    assert crawler._load_parse_cache(path,'hash') is not None
    settings['vlm']['model']='new-model'
    assert crawler._load_parse_cache(path,'hash') is not None


def test_figures_keep_source_page_and_are_saved_as_assets(monkeypatch,tmp_path):
    from crawlers.methods import curriculum_page
    path=tmp_path/'source.pdf';path.write_bytes(b'pdf')
    figure={'kind':'attachment_document_image','storage_path':str(tmp_path/'figure.png'),
            'analysis':{'searchText':'그림 설명'},'figure':{'pageNumber':2,'number':1,'bboxNormalized':[0,0,1,1]}}
    parsed={'page_count':2,'years':[{'page_number':1,'markdown':'<page number="1"><ocr>2025학년도 입학자 적용</ocr></page>'},
                                   {'page_number':2,'markdown':'<page number="2"><ocr>2026학년도 입학자 적용</ocr></page>'}],
            'derived_assets':[figure]}
    monkeypatch.setattr(curriculum_page,'parse',lambda _:parsed)
    crawler=CurriculumCrawler(CurriculumConfig('test_curriculum','교육과정','test','https://example.test','https://example.test/source.pdf','https://example.test',path))
    monkeypatch.setattr(crawler,'_download_document',lambda _:path)
    items=crawler.crawling()
    assert len(items[0]['assets'])==len(items[1]['assets'])==1
    assert items[0]['assets'][0]['kind']=='attachment_pdf'
    assert items[1]['assets'][0]['extra']['figure']['pageNumber']==2
    assert items[1]['assets'][0]['extra']['analysis']['searchText']=='그림 설명'
    assert items[1]['pre_refined'] and items[1]['extra']['retrieval_mode']=='curriculum_sql'
