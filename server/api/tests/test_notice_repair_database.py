import psycopg
import pytest

from test_database_assets import database
from test_hybrid_search_database import hybrid_database, make


def test_body_repair_preserves_other_fields_and_rolls_back_on_embedding_failure(hybrid_database, monkeypatch):
    from tools import repair_stored_notice as repair
    from db import documents
    monkeypatch.setattr(repair, 'sync_pool', documents.sync_pool)
    url, sid, _, _ = hybrid_database
    with psycopg.connect(url) as conn:
        cid = make(conn, sid, '수강 안내', '원래 본문', attachment='원래 첨부')
        asset_id = conn.execute('SELECT asset_id FROM content_asset WHERE content_id=%s',(cid,)).fetchone()[0]
    monkeypatch.setattr(repair, 'embed_document_chunks', lambda *a: [(0,a[1],[1.,0.],'body',None,{})])
    assert repair.repair_body(cid,'<table><tr><td>새 본문</td></tr></table>')['changed']
    with psycopg.connect(url) as conn:
        assert conn.execute('SELECT title,body_content FROM content WHERE content_id=%s',(cid,)).fetchone() == ('수강 안내','<table><tr><td>새 본문</td></tr></table>')
        assert conn.execute('SELECT asset_id FROM content_asset WHERE content_id=%s',(cid,)).fetchone()[0] == asset_id
    monkeypatch.setattr(repair, 'embed_document_chunks', lambda *a: (_ for _ in ()).throw(RuntimeError('inference failed')))
    with pytest.raises(RuntimeError,match='inference failed'):
        repair.repair_body(cid,'실패한 수정')
    with psycopg.connect(url) as conn:
        assert conn.execute('SELECT body_content FROM content WHERE content_id=%s',(cid,)).fetchone()[0] == '<table><tr><td>새 본문</td></tr></table>'
