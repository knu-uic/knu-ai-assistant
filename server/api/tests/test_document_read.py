"""Ordered original reads and real context budgeting, without model inference."""
import asyncio
import json
from pathlib import Path

import pytest

from common_tools.document_read import READ_RESULT_FITS, read_document


def document(text):
    from extractors.source_document import build_document
    from office_engine.blocks import table_from_html,build
    from bs4 import BeautifulSoup
    blocks=[]
    for node in BeautifulSoup(text,'html.parser').contents:
        if getattr(node,'name',None)=='table':blocks.append({'kind':'table','table':table_from_html(str(node))})
        else:blocks.extend({'kind':'text','text':part} for part in str(node).split('\n\n') if part.strip())
    doc=build(blocks)
    return {'blocks':doc['blocks'],'content_id':9, 'source_kind':'notice', 'title':'신청서',
            'url':'https://school/9', 'summary':None, 'content':text,
            'attachments':[], 'figures':[]}


def run(text, *, probe=None, **kwargs):
    token = READ_RESULT_FITS.set(probe)
    try:
        return asyncio.run(read_document(document(text), **kwargs))
    finally:
        READ_RESULT_FITS.reset(token)


def test_default_reads_beyond_old_6000_and_preserves_original():
    text = '신청서\n\n<table><tr><td colspan="2">참여여부</td><td>수요일</td></tr></table>\n\n' + '본문 '*2300
    value = run(text)
    assert len(text)>6000 and value['status']=='complete' and value['content'].rstrip()==text.rstrip()
    assert value['content_scope']=='whole_document' and value['next_action'] is None


def test_document_service_can_read_the_body_or_list_files_separately():
    from common_tools.documents import DocumentService

    stored = document('본문 위치\n\n첨부 내용')
    stored['blocks'][1].update(attachment_id=8, page_start=1, page_end=1)
    stored['attachments'] = [{'attachment_id': 8, 'filename': '별첨.pdf', 'page_count': 1}]

    class Provider:
        def document(self, key):
            return stored

    service = DocumentService({'knu': Provider()})
    full = asyncio.run(service.read('knu:document:9'))
    body = asyncio.run(service.read('knu:document:9', scope='body'))
    files = asyncio.run(service.read('knu:document:9', scope='attachments'))
    attachment = asyncio.run(service.read('knu:document:9', scope='attachments',
                                          file_ref='knu:file:8', page_start=1))
    assert '첨부 내용' in full['content']
    assert body['content'] == '본문 위치' and body['content_scope'] == 'document_body'
    assert files['attachments'][0]['file_ref'] == 'knu:file:8' and 'content' not in files
    assert attachment['content'] == '[Source page 1]\n\n첨부 내용'
    assert attachment['content_scope'] == 'attachment_pages'


def test_ordered_continuation_exact_and_snapshot_guard():
    text = '\n\n'.join(f'문단 {i}: '+'내용 '*250 for i in range(8))
    parts=[]; kwargs={'max_chars':1600}
    while True:
        value=run(text, **kwargs)
        parts.append(value['content'])
        if not value['has_more']: break
        kwargs={**value['next_arguments'], 'max_chars':1600}
        kwargs.pop('content_id');kwargs.pop('content_type',None)
    assert '\n\n'.join(parts).rstrip()==text.rstrip() and len(parts)>2
    changed=run(text+'변경', start_block=2, source_hash=value['source_hash'])
    assert changed['status']=='source_changed' and changed['content'] is None


def test_large_table_is_not_split_or_skipped():
    table='<table><tr><td>'+'값 '*3000+'</td></tr></table>'
    text='앞\n\n'+table+'\n\n뒤'
    first=run(text, max_chars=1000)
    assert first['content']=='앞' and first['has_more']
    blocked=run(text, max_chars=1000, start_block=first['next_start_block'])
    assert blocked['status']=='block_exceeds_budget' and blocked['content'] is None
    assert blocked['required_chars']==len(document(table)['blocks'][0]['table']['html'])
    assert blocked['next_start_block']==first['next_start_block']
    assert run(text, start_block=999)['status']=='invalid_range'






def test_table_row_paging_preserves_nested_tables_spans_and_exact_source():
    from office_engine.blocks import build, answer_text
    from common_tools.source_sections import units, review_projection
    table={'rows':14,'cols':2,'cells':[
        {'row':0,'column':0,'colspan':2,'header':True,'text':'제목'},
        {'row':1,'column':0,'rowspan':13,'text':'병합 분류'},
        *[{'row':r,'column':1,'text':f'원본 행 {r+1} '+('내용 '*30)} for r in range(1,14)]]}
    doc={'content_id':9,'title':'일반 표','attachments':[],**build([{'table':table}])}
    original=answer_text(doc['blocks'][0]); parts=[]; kwargs={'max_chars':600}
    while True:
        value=asyncio.run(read_document(doc,**kwargs))
        assert value['content'] and value['content_scope']=='table_rows'
        parts.append(value['content'])
        context=value['table_context']
        if context['row_start']>2:
            assert context['continuing_merged_cells'][0]['row']==2
            assert context['header_cells'][0]['row']==1
        if not value['has_more']: break
        kwargs={**value['next_arguments'],'max_chars':600};kwargs.pop('content_id')
    assert ''.join(parts)==original and len(parts)>2
    text,ranges,locations=review_projection(doc)
    assert ''.join(text[a:b] for a,b in ranges)==original
    assert [x['row'] for x in locations]==list(range(1,15))
    # A nested table's rows must never become separate outer source units.
    nested=build([{'table':{'cells':[{'row':0,'column':0,'blocks':[
        {'table':{'cells':[{'row':0,'column':0,'text':'안쪽 1'},
                           {'row':1,'column':0,'text':'안쪽 2'}]}}]}]}}])['blocks'][0]
    assert len(units(nested))==1
    assert answer_text(nested).count('<tr>')==3


def test_table_explicit_row_end_and_non_table_validation():
    value=run('<table>'+''.join(f'<tr><td>{i}</td></tr>' for i in range(6))+'</table>',
              start_row=2,end_row=3)
    assert value['returned_range']['row_end']==3 and not value['has_more']
    assert '1</td>' in value['content'] and '3</td>' not in value['content']
    assert run('본문',start_row=1)['status']=='invalid_range'
