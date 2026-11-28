"""Scope filtering precedes budgets, validates ownership, and survives continuation."""
import asyncio
from copy import deepcopy
import pytest
from office_engine.blocks import build
from common_tools.document_read import read_document


def sample():
    blocks=[{'kind':'text','text':'공지 본문 '+('앞부분 '*1000)}]
    for number in range(1,5):
        blocks += [{'kind':'text','text':f'PPT {number}슬라이드 '+('내용 '*120),'attachment_id':200,'attachment_name':'lecture.pptx','slide_number':number},
                   {'kind':'table','table':{'rows':1,'cells':[{'row':0,'column':0,'text':f'PPT {number} 표'}]},'attachment_id':200,'attachment_name':'lecture.pptx','slide_number':number},
                   {'kind':'figure','image':{'sha256':str(number)*64,'asset_id':300+number},'attachment_id':200,'attachment_name':'lecture.pptx','slide_number':number}]
    blocks += [{'kind':'text','text':'다른 PDF 본문','attachment_id':201,'page_start':1,'page_end':1},
               {'kind':'table','table':{'rows':1,'cells':[{'row':0,'column':0,'text':'시트 값'}]},'attachment_id':202,'sheet_name':'현황'},
               {'kind':'text','text':'Word 매핑 없음','attachment_id':203},
               {'kind':'text','text':'HWP 2~3페이지 걸친 표 설명','attachment_id':204,'page_start':2,'page_end':3}]
    doc=build(blocks)
    return {'content_id':100,'source_kind':'notice','title':'수업 자료','content':doc['text'],'blocks':doc['blocks'],
            'attachments':[{'attachment_id':200,'filename':'lecture.pptx','slide_count':4,'page_basis':'slide'},
                           {'attachment_id':201,'filename':'other.pdf','page_count':1,'page_basis':'original'},
                           {'attachment_id':202,'filename':'sheet.xlsx','page_count':2,'page_basis':'libreoffice_layout'},
                           {'attachment_id':203,'filename':'word.docx','page_count':2,'page_basis':'libreoffice_layout'},
                           {'attachment_id':204,'filename':'sample.hwpx','page_count':3,'page_basis':'rhwp_layout'}]}


def run(**kwargs):return asyncio.run(read_document(sample(),**kwargs))


def test_slide_scope_starts_at_hit_and_does_not_consume_body_budget():
    value=run(attachment_id=200,page_start=3,max_chars=700)
    assert value['status']=='complete' and value['selected_scope']['page_end']==3
    assert 'PPT 3슬라이드' in value['content'] and 'PPT 3 표' in value['content']
    assert '공지 본문' not in value['content'] and 'PPT 2' not in value['content'] and '다른 PDF' not in value['content']
    assert [i['asset_id'] for i in value['related_images']]==[303]
    assert all(b['slide_number']==3 and b['attachment_id']==200 for b in value['block_locations'])
    assert value['total_blocks']==3 and value['block_index_basis']=='selected_scope'


def test_whole_document_and_whole_attachment_remain_available():
    assert '공지 본문' in run(max_chars=120000)['content']
    attachment=run(attachment_id=200,max_chars=120000)
    assert '공지 본문' not in attachment['content'] and 'PPT 4' in attachment['content']
    assert '다른 PDF' not in attachment['content']


def test_neighbors_are_explicit_and_continuations_preserve_scope_and_end():
    value=run(attachment_id=200,page_start=2,page_end=3,max_chars=500,end_block=5)
    fragments=[]
    while True:
        assert value['selected_scope']['page_start']==2 and value['selected_scope']['page_end']==3
        fragments.append(value['content'])
        if not value['has_more']:break
        args=value['next_arguments'];assert args['attachment_id']==200 and args['end_block']==5
        args.pop('content_id');args.pop('content_type',None)
        value=run(**args,max_chars=500)
    joined='\n'.join(fragments)
    assert 'PPT 2' in joined and 'PPT 3' in joined and 'PPT 4' not in joined
    assert value['returned_range']['end_block']==5


@pytest.mark.parametrize('arguments,reason',[
    ({'page_start':3},'attachment_id_required'),
    ({'attachment_id':999},'attachment_not_in_document'),
    ({'attachment_id':200,'page_end':3},'page_start_required'),
    ({'attachment_id':200,'page_start':3,'page_end':2},'invalid_page_range'),
    ({'attachment_id':200,'page_start':5},'page_range_out_of_bounds'),
    ({'attachment_id':202,'page_start':1},'use_spreadsheets_query_for_sheets_rows_and_aggregates'),
    ({'attachment_id':203,'page_start':1},'stored_block_page_locations_unavailable'),
])
def test_invalid_or_unmapped_scope_does_not_fall_back_to_notice(arguments,reason):
    value=run(**arguments)
    assert value['content'] is None and value['reason']==reason and not value['related_images']


def test_unknown_total_and_empty_page_fail_without_inventing_locations():
    doc=sample();doc['attachments'][0].pop('slide_count')
    result=asyncio.run(read_document(doc,attachment_id=200,page_start=3))
    assert result['reason']=='total_page_count_unknown'
    doc=sample();doc['blocks']=[b for b in doc['blocks'] if b.get('slide_number')!=3]
    result=asyncio.run(read_document(doc,attachment_id=200,page_start=3))
    assert result['reason']=='no_stored_blocks_in_requested_pages'


def test_hash_binds_scope_and_source_snapshot():
    value=run(attachment_id=200,page_start=3)
    assert run(attachment_id=200,page_start=2,source_hash=value['source_hash'])['status']=='source_changed'
    changed=sample();changed['blocks'][0]['text']='수정됨'
    assert asyncio.run(read_document(changed,attachment_id=200,page_start=3,source_hash=value['source_hash']))['status']=='source_changed'


def test_cross_page_hwp_block_is_returned_whole():
    value=run(attachment_id=204,page_start=3)
    assert value['content']=='[Source page 2-3]\n\nHWP 2~3페이지 걸친 표 설명'
    assert value['block_locations'][0]['page_start']==2 and value['block_locations'][0]['page_end']==3


def test_slide_boundaries_are_explicit_in_returned_evidence():
    value=run(attachment_id=200,page_start=2,page_end=3)
    text=value['content']
    assert text.count('[Source slide 2]')==1 and text.count('[Source slide 3]')==1
    assert text.index('[Source slide 2]') < text.index('PPT 2슬라이드') < text.index('[Source slide 3]') < text.index('PPT 3슬라이드')
    assert '[Source slide 1]' not in text


def test_selected_single_oversized_table_returns_retry_in_same_scope():
    doc=sample();table=next(b for b in doc['blocks'] if b.get('slide_number')==3 and b['kind']=='table')
    table['table']['cells'][0]['text']='긴 표 '*2000
    from office_engine.blocks import normalize_table
    table['table']=normalize_table(table['table'])
    value=asyncio.run(read_document(doc,attachment_id=200,page_start=3,start_block=2,max_chars=100))
    assert value['status']=='block_exceeds_budget' and value['next_arguments']['attachment_id']==200
    assert value['next_arguments']['page_start']==3 and value['next_arguments']['page_end']==3


def test_private_client_scope_schema_and_data_api_routing(monkeypatch):
    from fastapi.testclient import TestClient
    from api.main import app
    from interfaces.mcp import server
    from interfaces.http.client.chat import _tool_catalog,_INSTRUCTIONS
    monkeypatch.setattr(server,'MCP_AUTH_TOKEN','scope-token')
    monkeypatch.setattr('adapters.knu_documents.get_stored_document',lambda *args:sample())
    base,_=asyncio.run(_tool_catalog())
    detail=next(t for t in base if t['name']=='documents_read')
    assert {'document_ref','file_ref','page_start','page_end'} <= detail['parameters']['properties'].keys()
    assert 'file_ref' in detail['description'] and 'Excel' in detail['description']
    client_detail=next(t for t in base if t['name']=='documents_read')
    assert 'content_type' not in client_detail['parameters']['properties']
    assert 'Respond in Korean' in _INSTRUCTIONS
    with TestClient(app) as client:
        response=client.post('/api/document-data/read',json={'document_ref':'knu:document:100','file_ref':'knu:file:200','page_start':3,'max_chars':1000})
        assert response.status_code==200
        value=response.json()
        source=client.post('/api/document-data/read',json={'source_ref':'knu:read:100/200/p3-3','max_chars':1000})
        assert source.status_code==200 and source.json()['content']==value['content']
    assert value['selected_scope']['page_start']==3 and 'PPT 3' in value['content'] and 'PPT 1' not in value['content']


def test_search_read_reference_bounds_rows_and_keeps_continuation_on_the_same_page():
    from common_tools.documents import DocumentService
    from common_tools.read_references import read_references

    stored = sample()
    class Provider:
        def document(self, _):
            return stored

    service = DocumentService({'knu': Provider()})
    refs = read_references({'document_ref': 'knu:document:100', 'file_ref': 'knu:file:200', 'page_start': 3}, {})
    first = asyncio.run(service.read(source_ref=refs['source_ref'], max_chars=400))
    assert first['has_more'] and first['next_arguments']['source_ref'] == refs['source_ref']
    second = asyncio.run(service.read(**first['next_arguments']))
    assert second['selected_scope']['page_start'] == 3 and not second['has_more']
    assert 'PPT 3 표' in second['content'] and 'PPT 4 표' not in second['content']

    table = next(b for b in stored['blocks'] if b.get('slide_number') == 3 and b['kind'] == 'table')
    refs = read_references({'document_ref': 'knu:document:100', 'file_ref': 'knu:file:200', 'page_start': 3},
                           {'block_id': table['id'], 'row': 1})
    rows = asyncio.run(service.read(source_ref=refs['table_ref']))
    assert rows['returned_range']['row_start'] == rows['returned_range']['row_end'] == 1
    assert 'PPT 3 표' in rows['content'] and not rows['has_more']
    with pytest.raises(ValueError, match='표 행 범위'):
        asyncio.run(service.read(source_ref=refs['table_ref'], end_row=2))
    with pytest.raises(ValueError, match='함께 지정'):
        asyncio.run(service.read(source_ref=refs['source_ref'], page_start=1))
    stale = asyncio.run(service.read(source_ref=refs['table_ref'].replace(table['id'], 'missing')))
    assert stale['status'] == 'source_changed' and stale['content'] is None


def test_search_source_keeps_navigation_metadata():
    from retrieval.evidence import compact_source
    source={'slide_number':3,'slide_count':4,'asset_id':200,'filename':'lecture.pptx','page_lookup_supported':True,'page_image_supported':True,'parser_internal':'hidden'}
    compact=compact_source(source)
    assert compact['slide_number']==3 and compact['page_lookup_supported']
    assert compact['slide_count']==4 and 'parser_internal' not in compact


def test_search_hit_provides_initial_read_arguments_without_continuation_hash():
    from retrieval.hybrid import detail_arguments
    row={'content_id':100,'attachment_id':200,'attachment_name':'lecture.pptx','source':{'slide_number':3,'slide_count':4,'block_id':'not-a-continuation-hash'}}
    assert detail_arguments(row)=={'document_ref':'knu:document:100','file_ref':'knu:file:200','page_start':3,'page_end':3}
    row['attachment_name']='source.pdf';row['source']={'page_start':2,'page_end':3,'page_count':4}
    assert detail_arguments(row)['page_end']==3
    row['source']['page_count']=None
    assert detail_arguments(row)=={'document_ref':'knu:document:100','file_ref':'knu:file:200'}
    row['attachment_name']='data.xlsx'
    assert detail_arguments(row) is None
