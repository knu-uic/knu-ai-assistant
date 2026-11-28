from interfaces.mcp.server import mcp as document_mcp
import asyncio

import pytest

from retrieval import hybrid as h


def keyword(cid, score=3, kind='notice'):
    return {'content_id': cid, 'source_kind': kind, 'title': f'자료 {cid}', 'url': f'https://school/{cid}',
            'summary': '', 'category': '일반(기타)', 'source_name': '학교', 'posted_at': None,
            'matched_excerpt': 'M1 max 수리 방법', 'keyword_score': score, 'keyword_fields': ['title']}


def vector(cid, score=.5, kind='notice', text='M1 max 수리 방법', source=None):
    return (f'https://school/{cid}', f'자료 {cid}', text, score, None, None, None,
            '일반(기타)', [], [], 'school', '학교', kind, None, '', '', [], [],
            'attachment', '안내.pdf', 40, source or {'page_start': 2, 'page_count': 3}, cid)


@pytest.fixture
def adapters(monkeypatch):
    calls = {'embed': [], 'vectors': [], 'rerank': [], 'keywords': []}
    def embedding(query):
        calls['embed'].append(query); return [1., 0.]
    def vectors(*args, **kw):
        calls['vectors'].append(kw); return [vector(1), vector(2, .8, kind='academic')]
    def keywords(*args, **kw):
        calls['keywords'].append(kw); return [keyword(1, 6), keyword(2, 2, 'academic')], 2
    def rerank(query, texts):
        calls['rerank'].append((query, texts)); return [.1, .9]
    monkeypatch.setattr(h, 'document_chunk_counts', lambda *_: {'source_chunk_count':1,'search_segment_count':2})
    monkeypatch.setattr(h, 'embed_query', embedding)
    monkeypatch.setattr(h, 'search_chunks', vectors)
    monkeypatch.setattr(h, 'search_keyword_documents', keywords)
    monkeypatch.setattr(h, 'rerank_scores', rerank)
    return calls


def test_keyword_candidates_are_reordered_by_semantics_without_adding_keyword_scores(adapters):
    result = h.search_documents('애플 M1 max 수리 방법', ['애플', 'M1 max'])
    assert adapters['embed'] == ['애플 M1 max 수리 방법']
    assert adapters['vectors'][0]['content_ids'] == [1, 2]
    assert result['candidates'][0]['content_id'] == 2
    assert result['candidates'][0]['keyword_score'] == 2
    assert result['candidates'][0]['rerank_score'] == .9
    assert result['ranking_method'] == 'rerank' and not result['semantic_fallback']
    assert adapters['keywords'][0]['match_mode'] == 'any'


def test_no_keywords_means_semantic_search_across_selected_scope(adapters):
    result = h.search_documents('등록금 나눠 내는 방법', [], content_type='academic')
    assert adapters['keywords'] == []
    assert adapters['vectors'][0]['content_type'] == 'academic'
    assert adapters['vectors'][0]['content_ids'] is None
    assert result['search_method'] == 'semantic' and not result['semantic_fallback']


def test_zero_keyword_matches_automatically_fall_back_to_semantic_search(adapters, monkeypatch):
    monkeypatch.setattr(h, 'search_keyword_documents', lambda *_a, **_k: ([], 0))
    result = h.search_documents('장학 신청 방법', ['원문에없는키워드'], departments=['컴퓨터공학과'], categories=['장학'])
    assert result['semantic_fallback'] and result['fallback_reason'] == 'no_keyword_matches'
    assert adapters['vectors'][0]['content_ids'] is None
    assert adapters['vectors'][0]['departments'] == ['컴퓨터공학과']
    assert adapters['vectors'][0]['categories'] == ['장학']


def test_keyword_document_scope_has_no_early_fifty_document_limit(adapters, monkeypatch):
    seen = []
    def all_documents(*_a, **kw):
        seen.append(kw)
        return [keyword(i) for i in range(1, 81)], 80
    monkeypatch.setattr(h, 'search_keyword_documents', all_documents)
    monkeypatch.setattr(h, 'search_chunks', lambda *_a, **kw: adapters['vectors'].append(kw) or [vector(80)])
    monkeypatch.setattr(h, 'rerank_scores', lambda *_: [.99]+[.1]*(h.RERANK_CANDIDATES-1))
    result = h.search_documents('수리', ['M1'])
    assert seen[0]['limit'] is None and seen[0]['offset'] == 0
    assert adapters['vectors'][0]['content_ids'] == list(range(1, 81))
    assert adapters['vectors'][0]['keywords'] == ['M1']
    assert result['keyword_total'] == 80
    assert result['candidates'][0]['content_id'] == 80
    assert result['ranked_chunk_count'] == h.RERANK_CANDIDATES


def test_disabled_reranker_uses_vector_order_and_reports_actual_score_type(adapters, monkeypatch):
    monkeypatch.setattr(h, 'rerank_scores', lambda *_: (_ for _ in ()).throw(RuntimeError('disabled')))
    result = h.search_documents('수리', ['M1'])
    assert result['ranking_method'] == 'vector' and result['warnings'] == ['reranker_unavailable']
    assert result['candidates'][0]['content_id'] == 2
    assert result['candidates'][0]['rerank_score'] is None


def test_keyword_documents_without_current_vectors_are_not_discarded(adapters, monkeypatch):
    monkeypatch.setattr(h, 'search_chunks', lambda *_a, **_k: [vector(1)])
    result = h.search_documents('수리', ['M1'])
    missing = next(c for c in result['candidates'] if c['content_id'] == 2)
    assert missing['vector_score'] is None and missing['source'] == {}
    assert 'keyword_candidates_without_current_vectors' in result['warnings']


def test_embedding_failure_keeps_keyword_sources_and_is_not_silent(adapters, monkeypatch):
    monkeypatch.setattr(h, 'embed_query', lambda *_: (_ for _ in ()).throw(RuntimeError('not installed')))
    result = h.search_documents('수리', ['M1'])
    assert {c['content_id'] for c in result['candidates']} == {1, 2}
    assert 'embedding_search_unavailable' in result['warnings']
    with pytest.raises(RuntimeError):
        h.search_documents('수리', [])


def test_scoped_academic_search_returns_whole_table_and_next_offset(adapters, monkeypatch):
    table = '<table>' + '원문' * 2450 + '</table>'
    monkeypatch.setattr(h, 'get_stored_document', lambda *_a, **_k: {'content_id': 2, 'source_kind': 'academic',
        'title': '학사안내', 'url': 'https://school/2', 'figures': [], 'attachments': [{'attachment_id': 40, 'page_count': 3}]})
    monkeypatch.setattr(h, 'search_chunks', lambda *_a, **_k: [vector(2, .9, 'academic', table), vector(2, .2, 'academic', '다음 '*800)])
    monkeypatch.setattr(h, 'search_document_text_chunks', lambda *_: [])
    monkeypatch.setattr(h, 'rerank_scores', lambda *_: [.9, .1])
    result = h.search_documents('안내', [], content_id=2, content_type='academic')
    assert result['evidence_chunks'][0]['content'] == table
    assert result['next_offset'] == 1 and result['attachments'][0]['page_count'] == 3
    assert result['evidence_chunks'][0]['source_kind'] == 'academic'
    assert result['evidence_chunks'][0]['source']['page_start'] == 2
    assert result['evidence_chunks'][0]['source_ref'] == 'knu:read:2/40/p2-2'
    second = h.search_documents('안내', [], content_id=2, content_type='academic', offset=1)
    assert second['next_offset'] is None


def test_turn_pagination_reuses_ranking_but_changed_scope_does_not(adapters):
    from api.chat_context import CURRENT_TURN, TurnContext
    token = CURRENT_TURN.set(TurnContext())
    try:
        h.search_documents('수리', ['M1'], limit=1)
        h.search_documents('수리', ['M1'], offset=1, limit=1)
        assert len(adapters['embed']) == len(adapters['rerank']) == 1
        h.search_documents('수리', ['M1'], content_type='academic')
        assert len(adapters['embed']) == 2
    finally:
        CURRENT_TURN.reset(token)


def test_empty_query_and_unknown_content_type_rejected(adapters):
    with pytest.raises(ValueError): h.search_documents(' ', [])
    with pytest.raises(ValueError): h.search_documents('수리', [], content_type='private')


@pytest.mark.parametrize('scoped', [False, True])
def test_excel_search_also_exposes_other_sheets_once_per_file(adapters, monkeypatch, scoped):
    rows = []
    for text in ['코드 | 대학교명', '51200000 | 공주대학교']:
        row = list(vector(1, text=text, source={'sheet_name': '1. 원소속대학 코드'}))
        row[19] = '추천자.xlsx'; rows.append(tuple(row))
    monkeypatch.setattr(h, 'search_chunks', lambda *_a, **_k: rows)
    monkeypatch.setattr(h, 'get_stored_document', lambda *_a, **_k: {
        'source_kind': 'notice', 'title': '추천', 'url': 'https://school/1', 'figures': [], 'attachments': []})
    seen = []
    def catalog(ids):
        seen.append(ids)
        return [{'attachment_id': 40, 'status': 'ok', 'sheet_names':
                 ['1. 원소속대학 코드', '2. 세부사항, 과정, 캠퍼스구분코드']}]
    monkeypatch.setattr(h, 'workbook_catalog', catalog)
    result = h.search_documents('캠퍼스 코드', [], content_id=1 if scoped else None)
    assert seen == [{40}]
    assert len(result['excel_workbooks']) == 1
    assert '캠퍼스구분코드' in result['excel_workbooks'][0]['sheet_names'][1]
    matched = result['evidence_chunks'] if scoped else result['candidates']
    assert all(r['source']['sheet_name'] == '1. 원소속대학 코드' for r in matched)


def test_non_excel_search_does_not_load_workbooks(adapters, monkeypatch):
    monkeypatch.setattr(h, 'workbook_catalog', lambda *_: pytest.fail('PDF must not load Excel'))
    assert 'excel_workbooks' not in h.search_documents('수리', [])


def test_global_search_keeps_multiple_chunks_and_paginates_by_chunk(adapters, monkeypatch):
    raw = [vector(1, text=f'근거 {i}') for i in range(7)]
    monkeypatch.setattr(h, 'search_chunks', lambda *_a, **_k: raw)
    monkeypatch.setattr(h, 'rerank_scores', lambda _q, texts: [.99-i*.01 for i in range(len(texts))])
    first = h.search_documents('질문', [], chunk_limit=4)
    assert len(first['candidates']) == 1
    assert len(first['candidates'][0]['matched_chunks']) == 4
    assert first['returned_chunk_count'] == 4 and first['next_offset'] == 4
    second = h.search_documents('질문', [], chunk_limit=4, offset=4)
    assert len(second['candidates'][0]['matched_chunks']) == 3 and second['next_offset'] is None
    assert first['total_candidates'] == 1 and first['ranked_chunk_count'] == 7


def test_six_documents_can_be_returned_with_default_five_target(adapters, monkeypatch):
    monkeypatch.setattr(h, 'search_chunks', lambda *_a, **_k: [vector(n) for n in range(1, 7)])
    monkeypatch.setattr(h, 'rerank_scores', lambda _q, texts: [.95]*len(texts))
    result = h.search_documents('질문', [])
    assert len(result['candidates']) == 6
    assert result['selection']['document_target'] == 5


def test_global_pool_is_bounded_and_reranker_called_once(adapters, monkeypatch):
    h.search_documents('질문', [])
    assert adapters['vectors'][0]['distinct_by_doc'] is False
    assert adapters['vectors'][0]['limit'] == h.RERANK_CANDIDATES
    assert len(adapters['rerank']) == 1


def test_preview_budget_is_bounded_without_dropping_continuation(adapters, monkeypatch):
    monkeypatch.setattr(h, 'search_chunks', lambda *_a, **_k: [vector(1, text='내용'*400) for _ in range(4)])
    monkeypatch.setattr(h, 'rerank_scores', lambda _q, texts: [.95]*len(texts))
    result = h.search_documents('질문', [], max_chars=1000)
    assert result['text_chars'] <= 1000 and result['next_offset'] is not None
    assert result['returned_chunk_count'] >= 1


def test_unified_catalog_and_optional_reader():
    from interfaces.http.client.chat import _tool_catalog
    definitions, tools = asyncio.run(_tool_catalog())
    assert {'knu_documents_search', 'documents_read'} <= tools.keys()
    assert not {'knu_search_notices', 'knu_search_notice_keywords', 'knu_search_academic_details',
                'knu_search_notice_chunks', 'knu_get_notice_detail', 'knu_get_academic_detail'} & tools.keys()
    schema = next(d['parameters'] for d in definitions if d['name'] == 'knu_documents_search')
    assert {'scope', 'query'} <= schema['properties'].keys()
    assert not {'content_id', 'table_id'} & schema['properties'].keys()


def test_academic_detail_does_not_cut_an_oversized_table(monkeypatch):
    from api.document_tools import DOCUMENT_TOOLS
    from office_engine.blocks import build,answer_text
    source=build([{'kind':'table','table':{'rows':1,'cells':[{'row':0,'column':0,'text':'원문'*7000}]}}])
    text=answer_text(source['blocks'][0])
    monkeypatch.setattr('adapters.knu_documents.get_stored_document', lambda *_a, **_k: {'content_id': 2, 'source_kind': 'academic',
        'content': text, 'blocks':source['blocks'], 'title': '학사안내', 'url': 'https://school/2', 'summary': '', 'figures': [], 'attachments': []})
    async def run():
        return (await DOCUMENT_TOOLS['documents_read'].run({'document_ref':'knu:document:2', 'max_chars': 6000})).structured_content
    result = asyncio.run(run())
    assert result['status'] == 'block_exceeds_budget' and result['content'] is None
    assert 'truncated' not in result
    assert result['next_start_block']==1 and result['required_chars']==len(text)
    assert result['read_order']=='source'
