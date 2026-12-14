from interfaces.mcp.server import mcp as document_mcp
import asyncio
import json

import psycopg
from psycopg.types.json import Jsonb
import pytest

from test_database_assets import database


@pytest.fixture
def hybrid_database(database, monkeypatch):
    from db import hybrid_search, documents
    from retrieval import hybrid
    from api import runtime_settings
    monkeypatch.setattr(hybrid_search, 'sync_pool', documents.sync_pool)
    def settings():
        return {'embedding': {'provider': 'test', 'model': 'hybrid', 'dimension': 2}}
    monkeypatch.setattr(documents, 'load_settings', settings)
    monkeypatch.setattr(hybrid, 'load_settings', settings)
    monkeypatch.setattr(hybrid, 'embed_query', lambda *_: [1., 0.])
    monkeypatch.setattr(hybrid, 'rerank_scores', lambda *_: (_ for _ in ()).throw(RuntimeError('disabled for exact cosine assertions')))
    return database


def make(conn, sid, title, body='', attachment='', kind='notice', model='hybrid', vec='[1,0]'):
    if kind == 'academic':
        sid = conn.execute("INSERT INTO source(code,name,kind) VALUES (%s,'학사안내','academic') RETURNING source_id", (title,)).fetchone()[0]
    category = conn.execute('SELECT category_id FROM category LIMIT 1').fetchone()[0]
    cid = conn.execute("""INSERT INTO content(source_id,url,title,content,body_content,category_id)
        VALUES (%s,%s,%s,%s,%s,%s) RETURNING content_id""",
        (sid,'https://example.test/'+title,title,body+'\n'+attachment,body,category)).fetchone()[0]
    did = conn.execute("""INSERT INTO embedding_dataset(provider,model,dimension,status)
        VALUES ('test',%s,2,'ready') ON CONFLICT DO NOTHING RETURNING embedding_dataset_id""", (model,)).fetchone()
    did = did[0] if did else conn.execute("SELECT embedding_dataset_id FROM embedding_dataset WHERE provider='test' AND model=%s AND dimension=2", (model,)).fetchone()[0]
    conn.execute("""INSERT INTO content_chunk(content_id,chunk_idx,content,chunk_type,embedding,
        embedding_provider,embedding_model,embedding_dimension,embedding_dataset_id,provenance)
        VALUES (%s,0,%s,%s,%s::vector,'test',%s,2,%s,%s)""",
        (cid,body or attachment or title,'attachment' if attachment and not body else 'body',vec,model,did,Jsonb({})))
    if attachment:
        conn.execute("""INSERT INTO content_asset(content_id,kind,filename,source_url,extracted_text)
            VALUES (%s,'attachment_pdf','안내.pdf','https://example.test/file',%s)""", (cid,attachment))
    return cid


def test_unicode_comparison_is_symmetric_and_returns_original_text(hybrid_database):
    from db.hybrid_search import search_keyword_documents
    from db.documents import search_chunks
    url, sid, _, _ = hybrid_database
    original = 'Ⅷ' * 160 + ' 자바프로그래밍Ⅱ → 확률및랜덤프로세스'
    with psycopg.connect(url) as conn:
        cid = make(conn, sid, '대체과목 안내', original)
    for keyword in ('자바프로그래밍Ⅱ', '자바프로그래밍II'):
        rows, count = search_keyword_documents([keyword], match_mode='any')
        assert count == 1 and rows[0]['content_id'] == cid
        assert '자바프로그래밍Ⅱ' in rows[0]['matched_excerpt']
        assert '자바프로그래밍II' not in rows[0]['matched_excerpt']
        vector = search_chunks([1., 0.], keywords=[keyword])
        assert vector[0][27] == 1
    with psycopg.connect(url) as conn:
        for source, term in [('가', '가'), ('５１０３８', '51038'), ('Ⅷ', 'VIII')]:
            excerpt = conn.execute('SELECT knu_keyword_excerpt(%s,%s,%s)', (source, '(?!)', term)).fetchone()[0]
            assert excerpt == source


def test_real_sql_scores_each_keyword_once_by_best_source_location(hybrid_database):
    from db.hybrid_search import search_keyword_documents
    url, sid, _, _ = hybrid_database
    with psycopg.connect(url) as conn:
        title = make(conn,sid,'애플 M1 max','애플 M1 max','애플 M1 max')
        body = make(conn,sid,'본문 안내','애플 M1 max')
        attachment = make(conn,sid,'첨부 안내','원문','애플 M1 max')
    rows, total = search_keyword_documents(['애플','M1 max'])
    assert total == 3
    assert [(r['content_id'],r['keyword_score']) for r in rows] == [(title,6),(body,4),(attachment,2)]
    assert rows[0]['keyword_fields'] == ['title','title']
    assert rows[1]['keyword_fields'] == ['body','body']
    assert rows[2]['keyword_fields'] == ['attachment','attachment']


def test_actual_vector_order_with_keyword_pool_and_notice_academic_filters(hybrid_database):
    from retrieval.hybrid import search_documents
    url, sid, _, _ = hybrid_database
    with psycopg.connect(url) as conn:
        specification = make(conn,sid,'애플 M1 max 사양','제품 사양',vec='[0,1]')
        repair = make(conn,sid,'수리 안내','애플 M1 max 수리 방법',kind='academic',vec='[1,0]')
        make(conn,sid,'키워드 미일치','다른 내용',vec='[1,0]')
    result = search_documents('애플 M1 max 수리 방법',['애플','M1 max'])
    assert [c['content_id'] for c in result['candidates']] == [repair,specification]
    assert result['candidates'][0]['vector_score'] == pytest.approx(1)
    assert result['candidates'][0]['source_kind'] == 'academic'
    assert result['ranking_method'] == 'vector'
    assert [c['content_id'] for c in search_documents('수리',['애플'],content_type='academic')['candidates']] == [repair]
    assert [c['content_id'] for c in search_documents('수리',['애플'],content_type='notice')['candidates']] == [specification]


def test_no_keywords_and_zero_matches_both_run_actual_semantic_query(hybrid_database):
    from retrieval.hybrid import search_documents
    url,sid,_,_=hybrid_database
    with psycopg.connect(url) as conn:
        aid = make(conn,sid,'학사 등록금 안내','등록금 분할납부 신청',kind='academic')
        make(conn,sid,'공지 등록금 안내','등록금 신청')
    plain = search_documents('등록금 나눠 내는 방법',[],content_type='academic')
    fallback = search_documents('등록금 나눠 내는 방법',['원문에없는단어'],content_type='academic')
    assert plain['search_method'] == fallback['search_method'] == 'semantic'
    assert not plain['semantic_fallback'] and fallback['semantic_fallback']
    assert [c['content_id'] for c in plain['candidates']] == [aid]
    assert [c['content_id'] for c in fallback['candidates']] == [aid]


def test_search_ref_reads_original_table_rows_in_both_transports(hybrid_database, monkeypatch):
    from fastapi.testclient import TestClient
    from api.document_tools import DOCUMENT_TOOLS
    from api.main import app
    from db.documents import insert_search_segments
    from embedding.search_inputs import projections
    from interfaces.mcp import server
    from test_mcp import _tool_call

    url, sid, _, _ = hybrid_database
    table = '<table><tr><th>서류</th></tr><tr><td>재학증명서</td></tr><tr><td>신청서</td></tr></table>'
    monkeypatch.setattr(server, 'MCP_AUTH_TOKEN', 'unit-mcp-token')
    with psycopg.connect(url) as conn:
        cid = make(conn, sid, '장학 제출 서류', table)
        parent, dataset = conn.execute('SELECT chunk_id,embedding_dataset_id FROM content_chunk WHERE content_id=%s', (cid,)).fetchone()
        insert_search_segments(conn, parent, dataset, [{**part, 'embedding': [1., 0.]} for part in projections(table)])
    results = []
    with TestClient(app) as client:
        search = _tool_call(client, 'unit-mcp-token', 'knu_documents_search',
                            {'query':'장학 제출 서류','keywords':['재학증명서']})
        candidates = [hit for candidate in search['candidates'] if candidate['content_id'] == cid
                      for hit in candidate['matched_chunks'] if hit.get('original_table_ref')]
        assert candidates
        args = {'source_ref': candidates[0]['original_table_ref']}
        response = client.post('/api/document-data/read', json=args)
        assert response.status_code == 200
        results.append(response.json())
    results.append(asyncio.run(DOCUMENT_TOOLS['documents_read'].run(args)).structured_content)
    assert all(result['status']=='complete' and result['content']==table for result in results)


def test_numbers_remain_substring_and_title_prefix_does_not_create_page(hybrid_database):
    from db.hybrid_search import search_keyword_documents
    from retrieval.hybrid import search_documents
    url,sid,_,_=hybrid_database
    with psycopg.connect(url) as conn:
        first = make(conn,sid,'51038 정류장','안내')
        second = make(conn,sid,'510380 정류장','안내')
    rows,total = search_keyword_documents(['51038'])
    assert total == 2 and {r['content_id'] for r in rows} == {first,second}
    result = search_documents('정류장',['51038'])
    assert all(not c['source'] and c['attachment_id'] is None for c in result['candidates'])


def test_attachment_only_match_keeps_actual_excerpt_even_without_merged_text(hybrid_database):
    from db.hybrid_search import search_keyword_documents
    url,sid,_,_=hybrid_database
    with psycopg.connect(url) as conn:
        cid=make(conn,sid,'첨부 접수 안내','별도 본문','510380 접수 안내')
        conn.execute("UPDATE content SET content=body_content WHERE content_id=%s",(cid,))
    rows,total=search_keyword_documents(['51038'])
    assert total==1 and rows[0]['keyword_score']==1
    assert rows[0]['keyword_fields']==['attachment']
    assert '510380' in rows[0]['matched_excerpt']


def test_sixty_first_keyword_document_can_supply_top_vector_chunk(hybrid_database):
    """The sole semantic answer must not be discarded by document-level LIMIT 50."""
    from retrieval.hybrid import search_documents
    url, sid, _, _ = hybrid_database
    with psycopg.connect(url) as conn:
        for i in range(60):
            make(conn, sid, f'대상 안내 {i}', '관련 없는 서론', vec='[0,1]')
        answer = make(conn, sid, '실제 정답', '대상 질문의 정확한 답', vec='[1,0]')
    result = search_documents('정확한 답', ['대상'])
    assert result['keyword_total'] == 61 and result['keyword_document_limit'] is None
    assert result['candidates'][0]['content_id'] == answer
    assert result['ranked_chunk_count'] == 50


def test_chunk_keyword_boost_changes_tied_or_near_vectors_not_all_attachment_rows(hybrid_database):
    from db.documents import search_chunks
    from retrieval.hybrid import _vector_row
    url, sid, _, _ = hybrid_database
    with psycopg.connect(url) as conn:
        cid = make(conn, sid, '별도 안내', '캠퍼스 정보', vec='[1,0]')
        conn.execute("UPDATE content_chunk SET chunk_type='attachment',content='다른 코드' WHERE content_id=%s", (cid,))
        conn.execute("""INSERT INTO content_chunk(content_id,chunk_idx,content,chunk_type,embedding,
            embedding_provider,embedding_model,embedding_dimension,embedding_dataset_id)
            SELECT content_id,1,'캠퍼스 본교 코드','attachment','[1,0]'::vector,
                embedding_provider,embedding_model,embedding_dimension,embedding_dataset_id
            FROM content_chunk WHERE content_id=%s""", (cid,))
    baseline = [_vector_row(r) for r in search_chunks([1.,0.], content_ids=[cid], keywords=['캠퍼스'], keyword_boost=0)]
    boosted = [_vector_row(r) for r in search_chunks([1.,0.], content_ids=[cid], keywords=['캠퍼스'], keyword_boost=.05)]
    assert baseline[0]['content'] == '다른 코드'
    assert boosted[0]['content'] == '캠퍼스 본교 코드'
    assert boosted[0]['chunk_kw_matches'] == ['캠퍼스'] and boosted[0]['location_tier'] == 1
    assert boosted[0]['chunk_direct_match_count'] == 1
    assert boosted[1]['chunk_direct_match_count'] == 0
    assert boosted[1]['hybrid_score'] == boosted[1]['vector_score']


def test_candidate_boost_uses_direct_coverage_not_title_or_location_weight(hybrid_database):
    from db.documents import search_chunks
    from retrieval.hybrid import _vector_row
    url, sid, _, _ = hybrid_database
    with psycopg.connect(url) as conn:
        title = make(conn, sid, '등록금 안내', '별도 내용')
        body = make(conn, sid, '본문 안내', '등록금 내용')
        attached = make(conn, sid, '첨부 안내', '', '등록금 내용')
    rows = [_vector_row(r) for r in search_chunks([1.,0.], keywords=['등록금'], keyword_boost=.05)]
    assert [r['content_id'] for r in rows] == [body, attached, title]
    assert [r['chunk_direct_match_count'] for r in rows] == [1,1,0]
    assert [r['location_tier'] for r in rows] == [2,1,0]
    assert rows[2]['title_match_count'] == 1 and rows[2]['title_kw_matches'] == ['등록금']
    assert all(0 <= r['hybrid_score']-r['vector_score'] <= .05+1e-12 for r in rows)


def test_embedding_context_prefix_does_not_count_as_source_keyword_hit(hybrid_database):
    from db.documents import search_chunks
    from retrieval.hybrid import _vector_row
    url, sid, _, _ = hybrid_database
    prefix = '등록금 검색 문맥\n'
    with psycopg.connect(url) as conn:
        cid = make(conn, sid, '별도 안내', '등록금 안내문')
        conn.execute('UPDATE content_chunk SET content=%s,provenance=%s WHERE content_id=%s',
                     (prefix+'별개의 내용', Jsonb({'content_offset':len(prefix)}), cid))
    row = _vector_row(search_chunks([1.,0.], content_ids=[cid], keywords=['등록금'], keyword_boost=.05)[0])
    assert row['chunk_direct_match_count'] == 0 and row['chunk_kw_matches'] == []
    assert row['location_tier'] == 0
    assert row['hybrid_score'] == row['vector_score']


def test_or_search_keeps_partial_matches_and_separates_document_and_chunk_coverage(hybrid_database):
    from retrieval.hybrid import search_documents
    url, sid, _, _ = hybrid_database
    with psycopg.connect(url) as conn:
        partial = make(conn, sid, '코드 안내', '본교 U141400001')
        split = make(conn, sid, '분산 안내', '캠퍼스 안내; 본교 안내')
        conn.execute("UPDATE content_chunk SET content='캠퍼스 안내' WHERE content_id=%s", (split,))
    result = search_documents('본교 캠퍼스 코드', ['캠퍼스','본교'])
    assert result['keyword_total'] == 2 and result['keyword_match'] == 'any'
    rows = {c['content_id']:c['matched_chunks'][0] for c in result['candidates']}
    assert rows[partial]['doc_keyword_match_count'] == 1
    assert rows[partial]['chunk_kw_matches'] == ['본교']
    assert rows[split]['doc_keyword_match_count'] == 2
    assert rows[split]['chunk_direct_match_count'] == 1
    assert rows[split]['chunk_kw_matches'] == ['캠퍼스']
    assert all(r['title_match_count']==0 for r in rows.values())


def test_academic_reader_scoped_table_and_attachment_page_metadata(hybrid_database):
    from db import documents
    from extractors.source_document import build_document
    from db.attachment_sources import list_attachments
    from interfaces.mcp import server
    import pymupdf
    url,sid,_,_=hybrid_database
    table = '<table>'+ '원문 '*2000 + '등록금 분할납부</table>'
    with psycopg.connect(url) as conn:
        aid = make(conn,sid,'학사 납부 안내','',table,kind='academic')
    with pymupdf.open() as pdf:
        pdf.new_page();pdf.new_page();raw=pdf.tobytes()
    documents.insert_assets(aid,[{'kind':'attachment_pdf','filename':'안내.pdf','source_url':'https://example.test/file',
        'raw_bytes':raw,'extracted_text':table,'extra':{'document':build_document(table,filename='안내.pdf',page_count=2)}}])
    attachment_id = list_attachments('https://example.test/학사 납부 안내')[0]['attachment_id']
    with psycopg.connect(url) as conn:
        conn.execute("UPDATE content_chunk SET source_asset_id=%s,attachment_name='안내.pdf',provenance=%s WHERE content_id=%s",
            (attachment_id,Jsonb({'page_start':2,'page_end':2,'page_count':2}),aid))
    async def run():
        tools=await server.mcp.get_tools()
        from api.document_tools import DOCUMENT_TOOLS
        detail=(await DOCUMENT_TOOLS['documents_read'].run({'document_ref':f'knu:document:{aid}'})).structured_content
        scoped=(await tools['knu_documents_search'].run({'query':'등록금 나눠 내는 방법','keywords':['등록금'],
            'scope':{'type':'document','document_ref':f'knu:document:{aid}'},'max_chars':10000})).structured_content
        return detail,scoped
    detail,scoped=asyncio.run(run())
    assert detail['status']=='complete' and table in detail['content']
    assert detail['source_kind']=='academic' and detail['attachments'][0]['page_count']==2
    assert scoped['evidence_chunks'][0]['content']==table
    assert scoped['evidence_chunks'][0]['source']['page_start']==2
    assert scoped['evidence_chunks'][0]['attachment_id']==attachment_id
    assert scoped['attachments'][0]['page_count']==2


def test_unembedded_keyword_document_is_retained_and_latest_dataset_text_only(hybrid_database):
    from retrieval.hybrid import search_documents
    url,sid,_,_=hybrid_database
    with psycopg.connect(url) as conn:
        cid=make(conn,sid,'51038 최신 원문','최신 안내',model='another-model')
        did=conn.execute("INSERT INTO embedding_dataset(provider,model,dimension,status) VALUES ('test','hybrid',2,'ready') RETURNING embedding_dataset_id").fetchone()[0]
        # Insert a stale active-model chunk with an older timestamp.
        conn.execute("""INSERT INTO content_chunk(content_id,chunk_idx,content,embedding,embedding_provider,embedding_model,
            embedding_dimension,embedding_dataset_id,created_at) VALUES (%s,0,'과거 원문','[1,0]','test','hybrid',2,%s,'2020-01-01')""",(cid,did))
    result=search_documents('정류장',['51038'])
    assert result['candidates'][0]['content_id']==cid
    assert result['candidates'][0]['vector_score'] is None
    assert '과거 원문' not in str(result['candidates'])


def test_building_and_rollback_datasets_keep_active_vectors_searchable(hybrid_database):
    from db.documents import search_chunks

    url, sid, _, _ = hybrid_database
    with psycopg.connect(url) as conn:
        cid = make(conn, sid, "장학 안내", "사용 중인 임베딩")
        replacement = conn.execute(
            """INSERT INTO embedding_dataset(provider,model,dimension,status)
               VALUES ('mlx','new-model',2,'building') RETURNING embedding_dataset_id"""
        ).fetchone()[0]
        conn.execute(
            """INSERT INTO content_chunk(content_id,chunk_idx,content,embedding,
               embedding_provider,embedding_model,embedding_dimension,embedding_dataset_id,
               created_at) VALUES (%s,0,'새 임베딩','[1,0]','mlx','new-model',2,%s,
               now()+interval '1 second')""",
            (cid, replacement),
        )
    assert [row[2] for row in search_chunks([1., 0.], content_ids=[cid], latest_only=True)] == [
        "사용 중인 임베딩"
    ]

    with psycopg.connect(url) as conn:
        conn.execute(
            "UPDATE embedding_dataset SET status='ready', completed_at=now() WHERE embedding_dataset_id=%s",
            (replacement,),
        )
        conn.execute(
            "UPDATE embedding_dataset SET completed_at=now() WHERE provider='test' AND model='hybrid'"
        )
    assert [row[2] for row in search_chunks([1., 0.], content_ids=[cid], latest_only=True)] == [
        "사용 중인 임베딩"
    ]
