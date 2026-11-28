import asyncio

import jsonschema
import pytest

from api.document_contracts import DOCUMENT_TOOL_ARGUMENTS
from embedding.search_inputs import projections, read_rows


def table(count=60):
    return '<table><thead><tr><th>과목명</th><th>학점</th></tr></thead>' + ''.join(
        f'<tr><td>자료구조-{i:03d}</td><td>3</td></tr>' for i in range(count)) + '</table>'


def test_budget_reader_covers_every_complete_row_and_repeats_headers():
    original=table()
    identity=projections(original)[0]['source']['table_id']
    next_row=1; covered=[]; rounds=0
    while next_row is not None:
        part=read_rows(original,identity,next_row, max_chars=450)
        assert len(part['content']) <= 450 and part['content'].endswith('</table>')
        assert '과목명' in part['content'] and '학점' in part['content']
        assert part['source']['content_scope']=='table_rows'
        covered.extend(range(part['source']['row_start'],part['source']['row_end']+1))
        next_row=part['next_row_start'];rounds+=1
    assert covered==list(range(1,62)) and rounds>1
    assert read_rows(original,identity,1,max_chars=len(original))['source']['content_scope']=='full_table'


def test_oversized_single_row_is_not_cut_or_skipped():
    original='<table><tr><th>내용</th></tr><tr><td>'+ '긴 원문'*2000+'</td></tr></table>'
    identity=projections(original)[0]['source']['table_id']
    part=read_rows(original,identity,2,max_chars=1000)
    assert part['content'] is None and part['status']=='row_exceeds_budget'
    assert part['next_row_start']==2 and part['required_chars']>1000


def test_table_arguments_are_not_accepted_by_search():
    with pytest.raises(ValueError):
        DOCUMENT_TOOL_ARGUMENTS['knu_documents_search'].validate_python({'query':'자료구조','table_id':'known'})


def test_table_reference_is_read_by_the_common_tool():
    from interfaces.mcp.server import mcp
    from api.document_tools import DOCUMENT_TOOLS

    tool = asyncio.run(mcp.get_tool('knu_documents_search'))
    request = {'source_ref': 'knu:table:9/' + 'a'*20 + '-1', 'start_row': 2}
    jsonschema.validate(request, DOCUMENT_TOOLS['documents_read'].parameters)
    assert not jsonschema.Draft202012Validator(tool.parameters).is_valid({'query':'자료구조','table_id':'known'})


def test_row_lookup_does_not_embed_and_preserves_its_retrieval_method(monkeypatch):
    from api.document_tools import DOCUMENT_TOOLS
    from retrieval import hybrid
    original=table();identity=projections(original)[0]['source']['table_id']
    def unexpected(*_a,**_k):raise AssertionError('table read invoked embedding')
    monkeypatch.setattr(hybrid,'embed_query',unexpected)
    def read(cid,tid,start,end=None,*,max_chars=None):
        part=read_rows(original,tid,start,end,max_chars=max_chars)
        return {**part,'source':part['source'],'content_scope':part['source']['content_scope']}
    monkeypatch.setattr('api.document_service.read_table_rows',read)
    ref=f'knu:table:9/{identity}'
    result=asyncio.run(DOCUMENT_TOOLS['documents_read'].run({'source_ref':ref,'max_chars':1000})).structured_content
    assert result['next_row_start']>1 and result['next_arguments']['source_ref']==ref
    assert result['text_chars']<=1000 and 'next_offset' not in result
    assert result['content_scope']=='table_rows'


def test_http_and_chat_read_the_exact_table_through_the_same_reference(monkeypatch):
    from fastapi.testclient import TestClient
    from api.main import app
    from api.document_tools import DOCUMENT_TOOLS
    from retrieval.evidence import model_search_result

    original=table(4)
    hit=projections(original)[0]['source']
    search=model_search_result({'candidates':[{'content_id':9,'matched_chunks':[{'source':hit}]}]})
    arguments={'source_ref':search['candidates'][0]['matched_chunks'][0]['original_table_ref']}
    def read(cid, table_id, start, end=None, *, max_chars=None):
        assert cid==9
        return read_rows(original, table_id, start, end, max_chars=max_chars)
    monkeypatch.setattr('api.document_service.read_table_rows', read)
    with TestClient(app) as client:
        external=client.post('/api/document-data/read',json=arguments)
    internal=asyncio.run(DOCUMENT_TOOLS['documents_read'].run(arguments)).structured_content
    assert external.status_code==200 and external.json()==internal
    assert internal['status']=='complete' and internal['content']==original


def test_row_embeddings_do_not_limit_tool_to_one_row_or_change_character_budget():
    original=table(12)
    parts=projections(original)
    assert len(parts)==12 and all(p['source']['row_start']==p['source']['row_end'] for p in parts)
    identity=parts[5]['source']['table_id']
    window=read_rows(original,identity,3,8,max_chars=1000)
    assert window['source']['row_start']==3 and window['source']['row_end']==8
    assert window['text_chars']<=1000 and window['next_row_start']==9
    assert '자료구조-001' in window['content'] and '자료구조-006' in window['content']
    assert read_rows(original,identity,1,13,max_chars=len(original))['content']==original
