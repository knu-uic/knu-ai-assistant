"""Actual public software curricula, fresh parsing and authenticated DB readback."""
from dataclasses import replace
from pathlib import Path
import hashlib
import os
import shutil

import psycopg
import pytest
from fastapi.testclient import TestClient

from test_database_assets import database
from test_mcp import _curriculum_lookup_args
from test_mcp import _tool_call


@pytest.mark.real_auth
def test_actual_software_pdf_set_is_resolved_without_mixing_transfer_or_overlaps(database, monkeypatch):
    supplied = os.getenv('KNU_SOFTWARE_TEST_DIR')
    if not supplied: pytest.skip('KNU_SOFTWARE_TEST_DIR: actual public source set required')
    supplied = Path(supplied)
    dsn, _, _, folder = database
    from crawlers.sites.academic.department.software import SOFTWARE_ACADEMIC_CRAWLERS
    from crawlers.methods.curriculum_page import CurriculumCrawler
    from pipelines import ingest
    from embedding import rebuild
    from db import documents, curriculum, users
    from api.deps import create_portal_access_token
    from api.main import app
    crawler = CurriculumCrawler(replace(SOFTWARE_ACADEMIC_CRAWLERS['software_curriculum'].config,
        document_cache_dir=folder / 'software'))
    monkeypatch.setattr(crawler, '_fetch_document_list_html', lambda: (supplied / 'source.html').read_text())
    def download(document):
        document.cache_path.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(supplied / (document.cache_path.stem + '.pdf'), document.cache_path)
        return document.cache_path
    monkeypatch.setattr(crawler, '_download_document', download)
    monkeypatch.setattr(ingest, 'CRAWLERS', [crawler])
    monkeypatch.setattr(ingest, 'init_db', lambda: None)
    def unexpected(*_a, **_k): raise AssertionError('curriculum must not embed')
    monkeypatch.setattr(ingest, 'embed_document_chunks', unexpected)
    monkeypatch.setattr(rebuild, 'sync_stale_datasets', unexpected)
    monkeypatch.setattr(curriculum, 'sync_pool', documents.sync_pool)
    monkeypatch.setattr(users, 'sync_pool', documents.sync_pool)
    ingest.run_ingest()
    from editorial_fixtures import approve_curriculum_fixtures
    with psycopg.connect(dsn) as approval_conn:
        approve_curriculum_fixtures(approval_conn)

    with psycopg.connect(dsn) as conn:
        assert conn.execute("SELECT count(*) FROM content WHERE content_type='academic'").fetchone()[0] == 9
        assert conn.execute('SELECT count(*) FROM content_chunk').fetchone()[0] == 0
        assert conn.execute('SELECT count(*) FROM content_asset_blob').fetchone()[0] == 9
        student = '202200123'
        conn.execute("INSERT INTO users(student_id,name,major,year) VALUES (%s,'실제 자료 검증','소프트웨어학과',1)",(student,))
    token = create_portal_access_token(student)
    with TestClient(app) as client:
        def lookup(year, kind='freshman'):
            return _tool_call(client, token, 'knu_documents_lookup', _curriculum_lookup_args({
                'departments':['소프트웨어공학과'],
                'admission_year':year,'admission_type':kind}))
        own = lookup(2022)
        assert own['status'] == 'ok' and own['total'] == 1
        assert '/781/' in own['pages'][0]['source_url']
        transferred = lookup(2022, 'transfer')
        assert transferred['status'] == 'ok' and '/1259/' in transferred['pages'][0]['source_url']
        for year, ident in [(2015,'785'),(2016,'784'),(2018,'783'),(2020,'782'),(2025,'1129')]:
            found = lookup(year)
            assert found['status'] == 'ok' and found['total'] == 1
            assert f'/{ident}/' in found['pages'][0]['source_url']
        assert lookup(2016)['pages'][0]['admission_year_end'] == 2016
        assert lookup(2020)['pages'][0]['admission_year_end'] == 2020
        assert '/1260/' in lookup(2020,'transfer')['pages'][0]['source_url']
        conflict = lookup(2026)
        assert conflict['status'] == 'requires_review' and not conflict['pages']
        assert len(conflict['review_candidates']) == 2
        assert lookup(2030)['status'] == 'not_found'
        raw = client.get(own['pages'][0]['download_url'], headers={'Authorization':'Bearer '+token})
        assert raw.status_code == 200
        assert hashlib.sha256(raw.content).digest() == hashlib.sha256((supplied / '781.pdf').read_bytes()).digest()
    report = os.getenv('KNU_SOFTWARE_SQL_REPORT')
    if report:
        import json
        Path(report).write_text(json.dumps({'regular_2022':own,'transfer_2022':transferred,'conflict_2026':conflict,
            'no_embedding':True,'source_blob_integrity':True},ensure_ascii=False,indent=2))
