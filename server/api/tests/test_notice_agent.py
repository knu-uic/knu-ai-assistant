from api.document_tools import DOCUMENT_TOOLS
from office_engine.blocks import build,answer_text
import asyncio
import json

import httpx
import pytest

from retrieval.evidence_budget import safe_prefix, whole_chunk_page




def test_page_resumes_at_the_first_chunk_that_did_not_fit():
    rows = [{'content': 'a' * 5000}, {'content': 'b' * 2000}, {'content': 'c' * 280}]
    first, omitted, cursor = whole_chunk_page(rows, 0, 5, 6000)
    assert first == rows[:1] and omitted == [] and cursor == 1
    second, omitted, cursor = whole_chunk_page(rows, cursor, 5, 6000)
    assert second == rows[1:] and omitted == [] and cursor is None


def test_oversized_table_has_source_and_can_be_read_with_larger_explicit_budget():
    table = '<table>' + 'x' * 7000 + '</table>'
    rows = [{'content': table, 'source': {'page_start': 2}, 'attachment_id': 9}]
    first, omitted, cursor = whole_chunk_page(rows, 0, 5, 6000)
    assert first == [] and cursor is None
    assert omitted[0]['content'] is None and omitted[0]['required_chars'] == len(table)
    assert omitted[0]['source']['page_start'] == 2
    assert whole_chunk_page(rows, 0, 5, 12000)[0] == rows






def row(index, content, notice_id):
    values = [None] * 23
    values[0:4] = [f'https://school/{notice_id}', f'공지 {notice_id}', content, .9]
    values[12] = 'notice'
    values[7], values[11], values[14] = '일반(기타)', '학교', '요약'
    values[17:23] = [[], 'attachment', '안내.pdf', 7, {'page_start': index + 1, 'page_end': index + 1}, notice_id]
    return tuple(values)


def test_candidates_group_notices_without_hard_document_cap_or_full_documents(monkeypatch):
    from retrieval import hybrid as m
    calls = []
    monkeypatch.setattr(m, 'embed_query', lambda *_: [1.0])
    monkeypatch.setattr(m, 'search_chunks', lambda _vector, **kwargs: calls.append(kwargs) or
                        [row(i, '관련 청크', i + 1) for i in range(8)])
    monkeypatch.setattr(m, 'rerank_scores', lambda _query, rows: [.99 for _ in rows])
    result = m.search_documents('승차 위치')
    assert calls[0]['distinct_by_doc'] is False
    assert len(result['candidates']) == 8
    assert all(len(c['matched_chunks']) == 1 for c in result['candidates'])
    assert all('body_content' not in c and 'content' not in c for c in result['candidates'])


def test_scoped_rerank_reaches_beyond_global_top_50(monkeypatch):
    from retrieval import hybrid as m
    monkeypatch.setattr(m,'document_chunk_counts',lambda *_: {'source_chunk_count':61,'search_segment_count':61})
    monkeypatch.setattr(m, 'get_stored_document', lambda *_a, **_k: {'content_id': 9, 'source_kind': 'notice', 'title': '공지', 'url': 'u', 'figures': [], 'attachments': []})
    calls = []
    monkeypatch.setattr(m, 'embed_query', lambda *_: [1.0])
    monkeypatch.setattr(m, 'search_chunks', lambda _vector, **kwargs: calls.append(kwargs) or
                        [row(i, f'전체 청크 {i}', 9) for i in range(61)])
    monkeypatch.setattr(m, 'rerank_scores', lambda _query, rows: [.99 for _ in rows])
    result = m.search_documents('문의', content_id=9, offset=50)
    assert calls[0]['content_ids'] == [9] and calls[0]['limit'] is None
    assert result['evidence_chunks'][0]['content'] == '전체 청크 50'
    assert result['next_offset'] == 55 and result['ranked_segment_count'] == 61 and result['source_chunk_count'] == 61


def test_next_offset_reuses_ranking_only_within_current_answer(monkeypatch):
    from retrieval import hybrid as m
    monkeypatch.setattr(m,'document_chunk_counts',lambda *_: {'source_chunk_count':61,'search_segment_count':61})
    monkeypatch.setattr(m, 'get_stored_document', lambda *_a, **_k: {'content_id': 9, 'source_kind': 'notice', 'title': '공지', 'url': 'u', 'figures': [], 'attachments': []})
    from api.chat_context import CURRENT_TURN, TurnContext
    calls = []
    monkeypatch.setattr(m, 'embed_query', lambda *_: [1.0])
    monkeypatch.setattr(m, 'search_chunks', lambda _vector, **kwargs: calls.append(kwargs) or
                        [row(i, f'청크 {i}', 9) for i in range(12)])
    monkeypatch.setattr(m, 'rerank_scores', lambda _query, rows: [.99 for _ in rows])
    token = CURRENT_TURN.set(TurnContext())
    try:
        assert m.search_documents('문의', content_id=9)['next_offset'] == 5
        assert m.search_documents('문의', content_id=9, offset=5)['next_offset'] == 10
        assert len(calls) == 1
        m.search_documents('새 검색어', content_id=9)
        assert len(calls) == 2
    finally:
        CURRENT_TURN.reset(token)
    m.search_documents('문의', content_id=9)
    assert len(calls) == 3






def test_short_notice_detail_passes_all_attachments_and_images_in_order(monkeypatch):
    from interfaces.mcp import server as m
    stored=build([{'kind':'text','text':'본문 앞'},{'kind':'figure','image':{'asset_id':8}},{'kind':'text','text':'본문 뒤'},{'kind':'table','table':{'rows':1,'cells':[{'row':0,'column':0,'text':'09:13'}]}}])
    content='\n\n'.join(answer_text(b) for b in stored['blocks'])
    monkeypatch.setattr('adapters.knu_documents.get_stored_document', lambda *_: {
        'content_id': 9, 'source_kind': 'notice', 'url': 'https://school/9', 'title': '통학버스', 'summary': '안내',
        'content': content,'blocks':stored['blocks'], 'attachments': [{'attachment_id': 7, 'filename': '안내.pdf'}],
        'figures': [{'asset_id': 8, 'number': 1, 'description': '위치 사진'}],
    })
    tool = DOCUMENT_TOOLS['documents_read']
    result = asyncio.run(tool.run({'document_ref':'knu:document:9'})).structured_content
    assert result['content'] == content and result['status'] == 'complete'
    assert result['related_images'][0]['asset_id'] == 8
    assert result['attachments'][0]['filename'] == '안내.pdf'


def test_notice_detail_uses_original_application_link_without_enriched_fields(monkeypatch):
    from interfaces.mcp import server as m
    source='접수는 https://forms.gle/example 에서 신청서를 제출하세요. 문의 041-000-0000'
    monkeypatch.setattr('adapters.knu_documents.get_stored_document', lambda *_: {'content_id': 9, 'source_kind': 'notice', 'url': 'https://school/9',
        'title': '장학', 'summary': '안내', 'content':source,'blocks':build([{'kind':'text','text':source}])['blocks'], 'attachments': [], 'figures': []})
    tool = DOCUMENT_TOOLS['documents_read']
    result=asyncio.run(tool.run({'document_ref':'knu:document:9'})).structured_content
    assert result['content']==source and 'application_url' not in result
    assert 'include_application_url' not in tool.parameters['properties']












def test_model_page_evidence_keeps_full_text_without_duplicate_parser_blocks():
    from api.figures import figure_evidence
    table = '<table>' + '검증 원문 ' * 600 + '</table>'
    payload = {'pages': [{'page': 2, 'text': table, 'blocks': [
        {'kind': 'table', 'origin': 'extracted', 'text': table, 'id': 'internal-id', 'start': 0},
        {'kind': 'figure', 'figure_marker': '[그림 1]', 'bbox': [0,0,1,1], 'bbox_unit': 'normalized'},
        {'kind': 'visual_description', 'origin': 'generated', 'figure_marker': '[그림 1]', 'text': '승차 위치 사진'},
    ]}]}
    before = json.dumps(payload)
    result = figure_evidence(payload, {})
    assert result['pages'][0]['text'] == table
    assert 'blocks' not in result['pages'][0]
    assert len(json.dumps(result)) < len(json.dumps(payload)) * .6
    assert result['pages'][0]['visual_regions'][-1]['description'] == '승차 위치 사진'
    assert json.dumps(payload) == before


def test_page_projection_retains_blocks_not_represented_in_native_page_text():
    from api.figures import figure_evidence
    table = '<table><tr><td>원문 차트 데이터 92</td></tr></table>'
    result = figure_evidence({'text': '페이지 파서의 본문', 'blocks': [
        {'kind': 'table', 'origin': 'extracted', 'text': table, 'order': 1},
    ]}, {})
    assert result['text'] == '페이지 파서의 본문'
    assert result['extra_text_blocks'][0]['text'] == table
