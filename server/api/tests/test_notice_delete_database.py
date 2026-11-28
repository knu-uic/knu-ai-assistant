"""Deletion is tested only in a disposable knu_asset_test database."""
from uuid import uuid4
import psycopg
import pytest
from fastapi.testclient import TestClient
from api.main import app
from api.runtime_settings import load_settings
from db import documents
from interfaces.http import admin
from test_database_assets import database, asset, png


@pytest.fixture
def client(database,monkeypatch):
    monkeypatch.setenv('KNU_ADMIN_TOKEN','notice-delete-test')
    class Redis:
        async def exists(self,key): return False
    async def redis(): return Redis()
    monkeypatch.setattr(admin,'get_arq_pool',redis)
    monkeypatch.setattr(admin,'rebuild_status',lambda:{'state':'idle'})
    with TestClient(app) as c: yield c


HEADERS={'Authorization':'Bearer notice-delete-test'}


@pytest.mark.parametrize('kind',['notice','academic'])
def test_delete_cascades_stored_data_retains_list_and_allows_recollection(database,client,kind):
    dsn,sid,cid,_=database
    documents.insert_assets(cid,[asset(png())])
    dimension=int(load_settings()['embedding']['dimension'])
    documents.insert_chunks(cid,[(0,'저장 원문',[1.0]+[0.0]*(dimension-1),'body',None,
        {'_search_segments':[{'content':'원문','embedding_text':'검색 입력','source':{},'embedding':[1.0]+[0.0]*(dimension-1)}]})])
    with psycopg.connect(dsn) as conn:
        conn.execute('UPDATE content SET content_type=%s WHERE content_id=%s',(kind,cid))
        conn.execute('UPDATE source SET kind=%s WHERE source_id=%s',(kind,sid))
        conn.execute("INSERT INTO crawl_url_state(url,source_id,title,status,checkpoint,stage,completed_at) VALUES('https://example.test/notice',%s,'Asset test','completed','{\"stale\":true}','DB 저장',now())",(sid,))
        conn.execute("INSERT INTO extraction_review(source_id,url,title,reason) VALUES(%s,'https://example.test/notice','test','review')",(sid,))
        conn.execute("INSERT INTO content_editorial(content_id,original,draft) VALUES(%s,'{}','{}')",(cid,))
        conn.execute("INSERT INTO content_editorial_revision(content_id,version,action,payload) VALUES(%s,1,'save','{}')",(cid,))
        conn.execute("""INSERT INTO document_analysis_job(job_id,identity,notice_url,filename,source_url,source_sha256,source_data,analysis_identity,state,phase)
            VALUES(%s,%s,'https://example.test/notice','a.pdf','https://example.test/file',%s,%s,%s,'complete','complete')""",(uuid4(),'a'*64,'b'*64,b'original','c'*64))
        before=conn.execute('SELECT asset_id FROM content_asset WHERE content_id=%s',(cid,)).fetchone()[0]
    assert client.delete(f'/api/admin/notices/{cid}').status_code==401
    response=client.delete(f'/api/admin/notices/{cid}',headers=HEADERS)
    assert response.status_code==200,response.text
    assert response.json()['deleted_assets']==1 and response.json()['deleted_chunks']==1
    with psycopg.connect(dsn) as conn:
        for table in ['content','content_asset','content_chunk','content_editorial','content_editorial_revision']:
            assert conn.execute(f'SELECT count(*) FROM {table} WHERE content_id=%s',(cid,)).fetchone()[0]==0
        assert conn.execute('SELECT count(*) FROM content_asset_blob WHERE asset_id=%s',(before,)).fetchone()[0]==0
        assert conn.execute('SELECT count(*) FROM content_chunk_search').fetchone()[0]==0
        assert conn.execute('SELECT count(*) FROM extraction_review').fetchone()[0]==0
        assert conn.execute('SELECT count(*) FROM document_analysis_job').fetchone()[0]==0
        assert conn.execute("SELECT status,checkpoint,stage,completed_at FROM crawl_url_state WHERE url='https://example.test/notice'").fetchone()==('discovered',None,None,None)
        assert conn.execute('SELECT total_chunks,completed_notices,total_notices FROM embedding_dataset').fetchone()==(0,0,0)
    assert documents.registered_detail_urls(sid,['https://example.test/notice'])
    assert client.get(f'/api/admin/notices/{cid}',headers=HEADERS).status_code==404
    assert client.delete(f'/api/admin/notices/{cid}',headers=HEADERS).status_code==404


def test_missing_registry_entry_is_kept_for_later_collection(database,client):
    dsn,_,cid,_=database
    assert client.delete(f'/api/admin/notices/{cid}',headers=HEADERS).status_code==200
    with psycopg.connect(dsn) as conn:
        assert conn.execute("SELECT title,status FROM crawl_url_state WHERE url='https://example.test/notice'").fetchone()==('Asset test','discovered')


def test_active_collection_prevents_delete_without_changing_data(database,client,monkeypatch):
    dsn,_,cid,_=database
    class Redis:
        async def exists(self,key): return True
    async def redis():return Redis()
    monkeypatch.setattr(admin,'get_arq_pool',redis)
    assert client.delete(f'/api/admin/notices/{cid}',headers=HEADERS).status_code==409
    with psycopg.connect(dsn) as conn:
        assert conn.execute('SELECT count(*) FROM content WHERE content_id=%s',(cid,)).fetchone()[0]==1


def test_processing_document_blocks_transaction_and_preserves_original(database,client):
    dsn,sid,cid,_=database
    with psycopg.connect(dsn) as conn:
        conn.execute("INSERT INTO crawl_url_state(url,source_id,title,status) VALUES('https://example.test/notice',%s,'Asset test','refining')",(sid,))
    assert client.delete(f'/api/admin/notices/{cid}',headers=HEADERS).status_code==409
    with psycopg.connect(dsn) as conn:
        assert conn.execute('SELECT count(*) FROM content WHERE content_id=%s',(cid,)).fetchone()[0]==1
        assert conn.execute("SELECT status FROM crawl_url_state WHERE url='https://example.test/notice'").fetchone()[0]=='refining'


def test_deleting_curriculum_year_preserves_shared_pdf_until_last_year(database,client):
    dsn,sid,cid,_=database
    original=b'%PDF-test-shared-original'
    documents.insert_assets(cid,[{'kind':'attachment_pdf','filename':'all-years.pdf',
        'source_url':'https://example.test/all-years.pdf','raw_bytes':original}])
    with psycopg.connect(dsn) as conn:
        conn.execute("UPDATE source SET code='test_curriculum',kind='academic' WHERE source_id=%s",(sid,))
        conn.execute("UPDATE content SET content_type='academic' WHERE content_id=%s",(cid,))
        sibling=conn.execute("INSERT INTO content(source_id,content_type,url,title,category_id,content) SELECT source_id,'academic','https://example.test/2026','2026학년도',category_id,'2026 내용' FROM content WHERE content_id=%s RETURNING content_id",(cid,)).fetchone()[0]
        aid=conn.execute('SELECT asset_id FROM content_asset WHERE content_id=%s',(cid,)).fetchone()[0]
    response=client.delete(f'/api/admin/notices/{cid}',headers=HEADERS)
    assert response.status_code==200,response.text
    assert response.json()['deleted_assets']==0
    with psycopg.connect(dsn) as conn:
        assert conn.execute('SELECT content_id FROM content_asset WHERE asset_id=%s',(aid,)).fetchone()==(sibling,)
        assert conn.execute('SELECT data FROM content_asset_blob WHERE asset_id=%s',(aid,)).fetchone()==(original,)
        assert conn.execute('SELECT content FROM content WHERE content_id=%s',(sibling,)).fetchone()==('2026 내용',)
    assert client.delete(f'/api/admin/notices/{sibling}',headers=HEADERS).status_code==200
    with psycopg.connect(dsn) as conn:
        assert conn.execute('SELECT count(*) FROM content_asset_blob WHERE asset_id=%s',(aid,)).fetchone()[0]==0


@pytest.mark.parametrize('busy',[False,True])
def test_curriculum_list_delete_is_atomic_and_includes_approved_documents(database,client,busy):
    dsn,sid,cid,_=database
    with psycopg.connect(dsn) as conn:
        conn.execute("UPDATE source SET code='test_curriculum',kind='academic' WHERE source_id=%s",(sid,))
        conn.execute("UPDATE content SET content_type='academic' WHERE content_id=%s",(cid,))
        sibling=conn.execute("INSERT INTO content(source_id,content_type,url,title,category_id,content) SELECT source_id,'academic','https://example.test/2026','2026학년도',category_id,'2026 내용' FROM content WHERE content_id=%s RETURNING content_id",(cid,)).fetchone()[0]
        conn.execute("INSERT INTO content_editorial(content_id,original,draft) VALUES(%s,'{}','{}')",(cid,))
        conn.execute("INSERT INTO crawl_url_state(url,source_id,title,status) VALUES('https://example.test/2026',%s,'2026',%s)",(sid,'refining' if busy else 'completed'))
    response=client.delete('/api/admin/notices/curriculum/test_curriculum',headers=HEADERS)
    assert response.status_code==(409 if busy else 200),response.text
    with psycopg.connect(dsn) as conn:
        assert conn.execute('SELECT count(*) FROM content WHERE source_id=%s',(sid,)).fetchone()[0]==(2 if busy else 0)
        assert conn.execute('SELECT count(*) FROM content_editorial WHERE content_id=%s',(cid,)).fetchone()[0]==(1 if busy else 0)
        assert conn.execute("SELECT status FROM crawl_url_state WHERE url='https://example.test/2026'").fetchone()[0]==('refining' if busy else 'discovered')
    if not busy:
        assert response.json()['deleted_ids']==[cid,sibling]


def test_curriculum_delete_rejects_other_source_types(database,client):
    assert client.delete('/api/admin/notices/curriculum/asset-test',headers=HEADERS).status_code==422
    assert client.delete('/api/admin/notices/curriculum/test_curriculum').status_code==401
