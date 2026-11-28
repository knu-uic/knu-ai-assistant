"""Dedicated PostgreSQL tests for actual keyword operators, indexes and sources."""
import asyncio
from datetime import date
import json

import psycopg
import pytest
from psycopg.types.json import Jsonb

from test_database_assets import database


@pytest.fixture
def keyword_database(database, monkeypatch):
    from db import hybrid_search, documents
    monkeypatch.setattr(hybrid_search, 'sync_pool', documents.sync_pool)
    return database


def notice(conn, sid, title, content, *, kind='notice', archived=False, year=2026):
    if kind != 'notice':
        sid = conn.execute("INSERT INTO source(code,name,kind) VALUES ('keyword-academic','학사 문서',%s) RETURNING source_id", (kind,)).fetchone()[0]
    category = conn.execute('SELECT category_id FROM category ORDER BY category_id LIMIT 1').fetchone()[0]
    return conn.execute("""INSERT INTO content(source_id,content_type,url,title,content,category_id,posted_at,archived_at)
        VALUES (%s,%s,%s,%s,%s,%s,%s,%s) RETURNING content_id""",
        (sid, kind, 'https://example.test/' + title, title, content, category, date(year, 1, 1), date.today() if archived else None)).fetchone()[0]


def dataset(conn, name='offline'):
    return conn.execute("""INSERT INTO embedding_dataset(provider,model,dimension,status)
        VALUES ('test',%s,1,'ready') RETURNING embedding_dataset_id""", (name,)).fetchone()[0]


def chunk(conn, cid, did, index, text, *, source=None, attachment_id=None, attachment_name=None):
    conn.execute("""INSERT INTO content_chunk(content_id,chunk_idx,content,chunk_type,attachment_name,
        source_asset_id,provenance,embedding,embedding_dataset_id,embedding_provider,embedding_model,embedding_dimension)
        VALUES (%s,%s,%s,'attachment',%s,%s,%s,'[1]'::vector,%s,'test','offline',1)""",
        (cid, index, text, attachment_name, attachment_id, Jsonb(source or {}), did))


def test_partial_identifiers_all_any_and_literal_special_characters(keyword_database):
    from db.hybrid_search import search_keyword_documents
    url, sid, _, _ = keyword_database
    with psycopg.connect(url) as conn:
        exact = notice(conn, sid, '정류장 안내 A', '첫마을 3단지 51038 승차 위치')
        longer = notice(conn, sid, '정류장 안내 B', '510380 탑승 안내')
        symbol = notice(conn, sid, '환급', '100% 환급 Room_1')
        notice(conn, sid, '다른 환급', '100원 RoomX1')
        notice(conn, sid, '학사 문서', '51038', kind='academic')
    rows, total = search_keyword_documents(['51038'], content_type='notice')
    assert total == 2 and {r['content_id'] for r in rows} == {exact, longer}
    rows, total = search_keyword_documents(['첫마을', '51038'])
    assert total == 1 and rows[0]['content_id'] == exact
    rows, total = search_keyword_documents(['첫마을', '51038'], match_mode='any', content_type='notice')
    assert total == 2
    assert search_keyword_documents(['100%'])[0][0]['content_id'] == symbol
    assert search_keyword_documents(['Room_1'])[0][0]['content_id'] == symbol
    assert search_keyword_documents(["' OR 1=1 --"])[1] == 0


def test_notice_ranking_filters_and_candidate_pagination(keyword_database):
    from db.hybrid_search import search_keyword_documents
    url, sid, _, _ = keyword_database
    with psycopg.connect(url) as conn:
        title = notice(conn, sid, '51038 제목 일치', '내용')
        body = notice(conn, sid, '본문 일치', '51038')
        historical = notice(conn, sid, '과거 공지', '51038', archived=True, year=2025)
    first, total = search_keyword_documents(['51038'], limit=1)
    assert total == 2 and first[0]['content_id'] == title
    second, _ = search_keyword_documents(['51038'], limit=1, offset=1)
    assert second[0]['content_id'] == body
    outside, total = search_keyword_documents(['51038'], offset=10)
    assert outside == [] and total == 2
    old, total = search_keyword_documents(['51038'], time_scope='historical', year=2025)
    assert total == 1 and old[0]['content_id'] == historical


def test_title_prefix_is_not_a_keyword_source_match(keyword_database):
    from db.hybrid_search import search_keyword_documents
    url, sid, _, _ = keyword_database
    with psycopg.connect(url) as conn:
        cid = notice(conn, sid, '51038 제목', '본문에는 번호가 없다')
        did = dataset(conn)
        prefix = '[공지: 51038 제목]\n'
        chunk(conn, cid, did, 0, prefix+'본문에는 번호가 없다', source={'content_offset':len(prefix),'page_start':9})
    candidate = search_keyword_documents(['51038'])[0][0]
    assert candidate['content_id']==cid and candidate['keyword_fields']==['title']
    assert 'source' not in candidate and 'attachment_id' not in candidate


def test_latest_chunk_text_is_used_without_embedding_model_configuration(keyword_database, monkeypatch):
    from db.hybrid_search import search_document_text_chunks
    from api import runtime_settings
    url, sid, _, _ = keyword_database
    with psycopg.connect(url) as conn:
        cid = notice(conn, sid, '버스', '51038')
        old = dataset(conn, 'old')
        new = dataset(conn, 'new')
        chunk(conn, cid, old, 0, '51038 구형 중복 청크')
        chunk(conn, cid, new, 0, '51038 최신 원문 청크')
    monkeypatch.setattr(runtime_settings, 'load_settings', lambda *_: pytest.fail('must not read embedding configuration'))
    rows = search_document_text_chunks(cid)
    assert len(rows) == 1 and rows[0]['content'] == '51038 최신 원문 청크'



def test_keyword_indexes_exist_for_notices_and_source_chunk_text(keyword_database):
    with psycopg.connect(keyword_database[0]) as conn:
        names = {r[0] for r in conn.execute("SELECT indexname FROM pg_indexes WHERE indexname LIKE 'idx_content%keyword%'").fetchall()}
    assert {'idx_content_keyword_title', 'idx_content_keyword_summary', 'idx_content_keyword_text', 'idx_content_chunk_keyword'} <= names
