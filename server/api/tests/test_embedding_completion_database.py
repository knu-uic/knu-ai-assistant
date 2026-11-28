"""Actual PostgreSQL writes, rollback, retries and HTTP dataset status."""
from pathlib import Path

import psycopg
import pytest
from fastapi.testclient import TestClient

from api.runtime_settings import load_settings
from db import documents
from embedding import datasets, rebuild, search_inputs
from test_database_assets import database


@pytest.fixture
def completion_database(database, monkeypatch):
    monkeypatch.setenv('KNU_ADMIN_TOKEN', 'embedding-completion-test')
    monkeypatch.setattr(rebuild, 'sync_pool', documents.sync_pool)
    from db import pool
    monkeypatch.setattr(pool, 'sync_pool', documents.sync_pool)
    rebuild._set_status(state='idle', dataset_id=None, error=None)
    return database


def vector():
    return [1.] + [0.] * (load_settings()['embedding']['dimension'] - 1)


def current():
    return datasets.find_dataset(load_settings()['embedding'])


def api_status(dataset_id):
    from api.main import app
    response = TestClient(app).get('/api/admin/settings/embedding-datasets',headers={'Authorization':'Bearer embedding-completion-test'})
    assert response.status_code == 200, response.text
    return next(item for item in response.json()['items'] if item['id'] == dataset_id)


def test_individual_notice_records_complete_time_and_api_ready(completion_database):
    _, _, cid, _ = completion_database
    did = datasets.active_dataset_id()
    assert api_status(did)['status'] == 'stale'  # A placeholder is not a finished dataset.
    documents.insert_chunks(cid, [(0, '공지 원문', vector())])
    value = current()
    assert value['status'] == 'ready' and value['completed_at'] is not None
    assert value['completed_at'] == value['last_synced_at']
    assert (value['completed_notices'], value['total_notices'], value['total_chunks']) == (1, 1, 1)
    assert api_status(did)['status'] == 'ready'
    datasets.activate_dataset(did)  # The same completion guard used by switching accepts it.
    documents.insert_chunks(cid, [(0, '수정한 공지 원문', vector())])
    assert current()['completed_at'] >= value['completed_at']
    assert api_status(did)['total_chunks'] == 1


def test_another_notice_does_not_hide_failed_search_inputs_and_retry_completes(completion_database, monkeypatch):
    dsn, sid, cid, _ = completion_database
    part = {'content':'표의 한 행', 'embedding_text':'표의 한 행', 'source':{}, 'embedding':None, 'error':'test failure'}
    documents.insert_chunks(cid, [(0, '표 원문', vector(), 'body', None, {'_search_segments':[part]})])
    did = current()['id']
    assert current()['status'] == 'failed' and current()['completed_at'] is None
    with psycopg.connect(dsn) as conn:
        other = conn.execute("INSERT INTO content(source_id,url,title,content,category_id) SELECT %s,'https://example.test/second','다른 공지','다른 원문',category_id FROM content WHERE content_id=%s RETURNING content_id", (sid,cid)).fetchone()[0]
    documents.insert_chunks(other, [(0, '다른 원문', vector())])
    assert api_status(did)['status'] == 'failed'
    assert current()['completed_at'] is None and current()['error']
    class Embedder:
        def embed_documents(self, texts):return [vector() for _ in texts]
    import model
    monkeypatch.setattr(model, 'get_embeddings', lambda *_: Embedder())
    monkeypatch.setattr(model, 'local_inference_slot', lambda *_: __import__('contextlib').nullcontext())
    result = search_inputs.retry_failed_segments(did)
    assert result == {'completed':1,'remaining':0}
    assert current()['completed_at'] is not None and current()['error'] is None
    assert api_status(did)['status'] == 'ready'


def test_missing_parent_vector_is_not_completed(completion_database):
    _, _, cid, _ = completion_database
    documents.insert_chunks(cid, [(0, '정상 원문', vector())])
    assert current()['completed_at']
    documents.insert_chunks(cid, [(0, '벡터 없는 원문', None)])
    assert current()['completed_at'] is None
    assert api_status(current()['id'])['status'] == 'failed'


def test_successful_active_save_preserves_retained_dataset_staleness(completion_database):
    _, _, cid, _ = completion_database
    target = {**load_settings()['embedding'], 'model':'retained-test'}
    did = datasets.ensure_dataset(target, status='ready')
    documents.insert_chunks(cid, [(0,'이전 데이터',vector())], embedding=target, dataset_id=did)
    completed = datasets.get_dataset(did)['completed_at']
    documents.insert_chunks(cid, [(0,'현재 데이터',vector())])
    retained = api_status(did)
    assert retained['status'] == 'stale' and retained['completed_at']
    assert datasets.get_dataset(did)['completed_at'] == completed
    assert api_status(current()['id'])['status'] == 'ready'


def test_individual_save_does_not_finish_a_running_bulk_build(completion_database):
    dsn, _, cid, _ = completion_database
    did = datasets.active_dataset_id()
    with psycopg.connect(dsn) as owner:
        owner.execute('SELECT pg_advisory_lock(%s,%s)', (rebuild._ADVISORY_LOCK_NAMESPACE,did))
        owner.execute("UPDATE embedding_dataset SET status='building',completed_notices=2,total_notices=10 WHERE embedding_dataset_id=%s", (did,))
        owner.commit()
        documents.insert_chunks(cid, [(0,'동시에 저장된 공지',vector())])
        value = current()
        assert value['status'] == 'building' and value['completed_at'] is None
        assert (value['completed_notices'], value['total_notices']) == (2,10)
        assert api_status(did)['status'] == 'building'


def test_vector_and_completion_metadata_roll_back_together(completion_database):
    dsn, _, cid, _ = completion_database
    did = datasets.active_dataset_id()
    with pytest.raises(RuntimeError, match='rollback'):
        with psycopg.connect(dsn) as conn:
            documents.insert_chunks(cid, [(0,'커밋되지 않은 원문',vector())], connection=conn, dataset_id=did)
            assert conn.execute('SELECT completed_at FROM embedding_dataset WHERE embedding_dataset_id=%s',(did,)).fetchone()[0]
            raise RuntimeError('rollback')
    with psycopg.connect(dsn) as conn:
        assert conn.execute('SELECT count(*) FROM content_chunk WHERE embedding_dataset_id=%s',(did,)).fetchone()[0] == 0
    assert current()['completed_at'] is None
    assert api_status(did)['status'] == 'stale'


def test_concurrent_individual_saves_count_both_committed_notices(completion_database, monkeypatch):
    from concurrent.futures import ThreadPoolExecutor
    from threading import Event
    dsn, sid, cid, _ = completion_database
    did = datasets.active_dataset_id()
    with psycopg.connect(dsn) as setup:
        other = setup.execute("INSERT INTO content(source_id,url,title,content,category_id) SELECT %s,'https://example.test/concurrent','다른 공지','다른 원문',category_id FROM content WHERE content_id=%s RETURNING content_id", (sid,cid)).fetchone()[0]
    waiting = Event()
    original = datasets.record_incremental_completion
    with psycopg.connect(dsn) as first, ThreadPoolExecutor(max_workers=1) as threads:
        def record(conn, identity):
            if conn.info.backend_pid != first.info.backend_pid:waiting.set()
            return original(conn, identity)
        monkeypatch.setattr(datasets, 'record_incremental_completion', record)
        documents.insert_chunks(cid, [(0,'첫 공지',vector())], connection=first, dataset_id=did)
        def second_save():
            with psycopg.connect(dsn) as second:
                documents.insert_chunks(other, [(0,'다른 공지',vector())], connection=second, dataset_id=did)
        pending = threads.submit(second_save)
        try:
            assert waiting.wait(timeout=5), 'Second save did not reach dataset accounting'
        finally:
            first.commit()
        pending.result(timeout=10)
    value = current()
    assert (value['completed_notices'],value['total_notices'],value['total_chunks']) == (2,2,2)
    assert api_status(did)['status'] == 'ready'


@pytest.mark.parametrize('case',['valid','stale','failed','building','no_sync_time','wrong_count','missing_vector','failed_input','uninitialised'])
def test_completion_repair_is_conservative_idempotent_and_preserves_vectors(completion_database, case):
    dsn, _, cid, _ = completion_database
    if case != 'uninitialised':documents.insert_chunks(cid, [(0,'원문 보존',vector())])
    did = datasets.active_dataset_id()
    with psycopg.connect(dsn) as conn:
        conn.execute("UPDATE embedding_dataset SET status='ready',completed_at=NULL WHERE embedding_dataset_id=%s",(did,))
        if case in {'stale','failed','building'}:conn.execute('UPDATE embedding_dataset SET status=%s WHERE embedding_dataset_id=%s',(case,did))
        if case == 'no_sync_time':conn.execute('UPDATE embedding_dataset SET last_synced_at=NULL WHERE embedding_dataset_id=%s',(did,))
        if case == 'wrong_count':conn.execute('UPDATE embedding_dataset SET total_chunks=total_chunks+1 WHERE embedding_dataset_id=%s',(did,))
        if case == 'missing_vector':conn.execute('UPDATE content_chunk SET embedding=NULL WHERE embedding_dataset_id=%s',(did,))
        if case == 'failed_input':conn.execute("INSERT INTO content_chunk_search(parent_chunk_id,embedding_dataset_id,segment_idx,content,embedding_text,provenance,embedding,error) SELECT chunk_id,embedding_dataset_id,0,'원문','입력','{}',NULL,'failure' FROM content_chunk WHERE embedding_dataset_id=%s",(did,))
        before=conn.execute('SELECT chunk_id,content,embedding::text FROM content_chunk ORDER BY chunk_id').fetchall()
        query=(Path(__file__).parents[1]/'migrations/035_incremental_embedding_completion.sql').read_text()
        conn.execute(query)
        first=conn.execute('SELECT status,completed_at,last_synced_at FROM embedding_dataset WHERE embedding_dataset_id=%s',(did,)).fetchone()
        conn.execute(query)
        assert conn.execute('SELECT status,completed_at,last_synced_at FROM embedding_dataset WHERE embedding_dataset_id=%s',(did,)).fetchone() == first
        assert conn.execute('SELECT chunk_id,content,embedding::text FROM content_chunk ORDER BY chunk_id').fetchall() == before
    if case == 'valid':
        assert first[0] == 'ready' and first[1] == first[2] and first[1] is not None
        assert api_status(did)['status'] == 'ready'
    else:
        assert first[1] is None
