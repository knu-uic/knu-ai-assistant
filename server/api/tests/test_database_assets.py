import asyncio
import base64
import hashlib
import io
import os
from contextlib import contextmanager, asynccontextmanager
from pathlib import Path
from urllib.parse import urlsplit
from uuid import uuid4

import psycopg
import pytest
from fastapi.testclient import TestClient
from PIL import Image
from api import asset_files
from db import assets, documents


def png():
    output=io.BytesIO()
    Image.new("RGB",(180,100),"red").save(output,"PNG")
    return output.getvalue()


def test_missing_pdf_total_is_saved_before_any_page_query(database):
    import pymupdf
    from db.attachment_sources import list_attachments
    _, _, cid, _ = database
    with pymupdf.open() as source:
        for _ in range(3):
            source.new_page()
        raw = source.tobytes()
    documents.insert_assets(cid, [{"kind": "attachment_pdf", "filename": "missing.pdf",
        "source_url": "https://example.test/file", "raw_bytes": raw}])
    metadata = list_attachments("https://example.test/notice")[0]
    assert metadata["page_count"] == 3 and metadata["count_status"] == "known"
    assert metadata["page_lookup_supported"]
    detail = documents.get_stored_document(cid, content_type="notice")
    assert detail["attachments"][0]["page_count"] == 3


def test_old_total_backfill_is_idempotent_and_preserves_blob_chunks_and_vectors(database):
    import pymupdf
    from psycopg.types.json import Jsonb
    from db.attachment_sources import list_attachments, refresh_pagination
    from api.runtime_settings import load_settings
    from embedding.embed import prepare_document_chunks
    from extractors.source_document import build_document
    url, _, cid, _ = database
    with pymupdf.open() as source:
        source.new_page()
        source.new_page()
        raw = source.tobytes()
    text = "[PDF 2페이지]\n원문 유지"
    document = build_document(text, filename="old.pdf", source_digest=hashlib.sha256(raw).hexdigest(), page_count=2)
    documents.insert_assets(cid, [{"kind": "attachment_pdf", "filename": "old.pdf", "raw_bytes": raw,
        "source_url": "https://example.test/file", "extra": {"document": document, "keep": "original-extra"}}])
    aid = list_attachments("https://example.test/notice")[0]["attachment_id"]
    dim = int(load_settings()["embedding"]["dimension"])
    prepared = prepare_document_chunks("공지", "", [{"name": "old.pdf", "text": text, "document": document}], include_provenance=True)
    documents.insert_chunks(cid, [(i, value, [1.0]+[0.0]*(dim-1), kind, name, provenance)
                                  for i, value, kind, name, provenance in prepared])
    with psycopg.connect(url) as conn:
        old = conn.execute("SELECT extra->'document' FROM content_asset WHERE asset_id=%s", (aid,)).fetchone()[0]
        for key in ("page_count", "count_status"):
            old.pop(key, None)
        conn.execute("UPDATE content_asset SET extra=jsonb_set(extra,'{document}',%s) WHERE asset_id=%s", (Jsonb(old), aid))
        conn.execute("UPDATE content_chunk SET provenance=provenance-'page_count'-'count_status' WHERE source_asset_id=%s", (aid,))
        before = conn.execute("SELECT chunk_idx,content,embedding::text FROM content_chunk WHERE content_id=%s ORDER BY chunk_idx", (cid,)).fetchall()
    assert list_attachments("https://example.test/notice")[0]["count_status"] == "unknown"
    assert refresh_pagination(aid)["changed"]
    assert list_attachments("https://example.test/notice")[0]["count_status"] == "unknown"
    assert refresh_pagination(aid, apply=True)["page_count"] == 2
    assert not refresh_pagination(aid, apply=True)["changed"]
    with psycopg.connect(url) as conn:
        after = conn.execute("SELECT chunk_idx,content,embedding::text FROM content_chunk WHERE content_id=%s ORDER BY chunk_idx", (cid,)).fetchall()
        assert before == after
        assert conn.execute("SELECT data,sha256 FROM content_asset_blob WHERE asset_id=%s", (aid,)).fetchone() == (raw, hashlib.sha256(raw).hexdigest())
        assert conn.execute("SELECT extra->>'keep' FROM content_asset WHERE asset_id=%s", (aid,)).fetchone()[0] == "original-extra"
        assert all(row[0]["page_count"] == 2 and row[0]["count_status"] == "known" for row in
                   conn.execute("SELECT provenance FROM content_chunk WHERE source_asset_id=%s", (aid,)).fetchall())


def test_stored_word_view_total_is_known_before_page_lookup(database):
    import pymupdf
    from db.attachment_sources import list_attachments
    _, _, cid, _ = database
    with pymupdf.open() as view:
        view.new_page()
        view.new_page()
        raw = view.tobytes()
    digest = hashlib.sha256(raw).hexdigest()
    documents.insert_assets(cid, [
        {"kind": "attachment_docx", "filename": "notice.docx", "source_url": "https://example.test/file",
         "raw_bytes": b"original-word", "extra": {"document": {"view_sha256": digest}}},
        {"kind": "attachment_rendered_pdf", "filename": "rendered-view.pdf", "source_url": "https://example.test/file",
         "raw_bytes": raw, "extra": {"parentAttachment": "notice.docx"}}])
    metadata = list_attachments("https://example.test/notice")[0]
    assert metadata["page_count"] == 2 and metadata["page_basis"] == "libreoffice_layout"
    assert metadata["count_status"] == "known" and metadata["page_lookup_supported"]
    with psycopg.connect(database[0]) as conn:
        stored = conn.execute("SELECT extra->'document' FROM content_asset WHERE content_id=%s AND kind='attachment_docx'", (cid,)).fetchone()[0]
        assert "pagination_reason" not in stored
    # A stale view hash must not advertise a screen that no longer exists.
    with psycopg.connect(database[0]) as conn:
        conn.execute("DELETE FROM content_asset WHERE content_id=%s AND kind='attachment_rendered_pdf'", (cid,))
    metadata = list_attachments("https://example.test/notice")[0]
    assert metadata["page_count"] == 2 and not metadata["page_lookup_supported"]


@pytest.mark.parametrize("extra", [{}, {"document": None}, None])
def test_old_missing_or_json_null_document_metadata_can_be_backfilled(database, extra):
    import pymupdf
    from psycopg.types.json import Jsonb
    from db.attachment_sources import list_attachments, refresh_pagination
    url, _, cid, _ = database
    with pymupdf.open() as source:
        source.new_page()
        raw = source.tobytes()
    documents.insert_assets(cid, [{"kind": "attachment_pdf", "filename": "old.pdf", "raw_bytes": raw,
        "source_url": "https://example.test/file"}])
    aid = list_attachments("https://example.test/notice")[0]["attachment_id"]
    with psycopg.connect(url) as conn:
        conn.execute("UPDATE content_asset SET extra=%s WHERE asset_id=%s", (Jsonb(extra), aid))
    assert refresh_pagination(aid, apply=True)["page_count"] == 1
    assert not refresh_pagination(aid, apply=True)["changed"]


def test_payload_checks_hash_and_preserves_real_empty_files():
    assert assets.payload({"raw_bytes":b""}) == (b"",hashlib.sha256(b"").hexdigest())
    with pytest.raises(ValueError,match="SHA-256"):
        assets.payload({"raw_bytes":b"data","sha256":"bad"})
    assert assets.payload({"source_url":"https://example.test"}) is None


def test_rendered_ppt_lookup_uses_saved_pdf_after_working_files_disappear(database):
    from pptx import Presentation
    from pptx.util import Inches
    from extractors.office import read_office
    from extractors.office_render import executable
    from db.attachment_sources import load_attachment, list_attachments
    from extractors.attachment_pages import read_pages
    import shutil
    try:
        executable()
    except RuntimeError:
        pytest.skip("LibreOffice runtime not installed")
    _, _, cid, folder = database
    deck = Presentation(); slide = deck.slides.add_slide(deck.slide_layouts[6])
    slide.shapes.add_textbox(Inches(1), Inches(1), Inches(4), Inches(1)).text = "Saved screen"
    output = io.BytesIO(); deck.save(output); data = output.getvalue()
    result = read_office(data, "saved.pptx", folder)
    source = "https://example.test/file"
    items = [{"kind":"attachment_ppt","filename":"saved.pptx","source_url":source,
              "mime_type":"application/vnd.openxmlformats-officedocument.presentationml.presentation","raw_bytes":data,
              "extra":{"document":result["document"]}}]
    items += [{**a,"source_url":source,"order_idx":n,"extra":{"parentAttachment":"saved.pptx"}} for n,a in enumerate(result["derived_assets"],1)]
    documents.insert_assets(cid, items)
    with psycopg.connect(database[0]) as conn:
        aid = conn.execute("SELECT asset_id FROM content_asset WHERE content_id=%s AND kind='attachment_ppt'", (cid,)).fetchone()[0]
    shutil.rmtree(folder / "documents")
    saved = load_attachment(aid)
    metadata = list_attachments("https://example.test/notice")[0]
    assert metadata["slide_count"] == 1 and "page_count" not in metadata
    assert saved["data"] == data and saved["view_data"]
    pages, total = read_pages(saved["data"], saved["filename"], 1, view_data=saved["view_data"], document=saved["document"])
    assert total == 1 and pages[0]["slide_number"] == 1 and "page" not in pages[0]
    from api.main import app
    response = TestClient(app).get(f"/api/notice-attachments/{aid}/pages/1/image")
    assert response.status_code == 200 and response.content == pages[0]["image"]


def test_verify_rejects_corruption():
    with pytest.raises(ValueError):
        assets.verify(b"changed",hashlib.sha256(b"old").hexdigest(),7)


@pytest.fixture
def database(tmp_path,monkeypatch):
    url=os.getenv("KNU_ASSET_TEST_DATABASE_URL")
    if not url:
        pytest.skip("KNU_ASSET_TEST_DATABASE_URL: dedicated migrated PostgreSQL required")
    if not urlsplit(url).path.startswith("/knu_asset_test"):
        pytest.fail("Integration tests may only replace a dedicated knu_asset_test database")
    monkeypatch.setenv("DATABASE_URL",url)
    monkeypatch.setenv("DOCUMENT_ASSETS_ROOT",str(tmp_path))
    monkeypatch.setattr(asset_files,"ASSETS_ROOT",tmp_path)
    monkeypatch.setattr(assets,"ASSETS_ROOT",tmp_path)
    class SyncPool:
        @contextmanager
        def connection(self):
            with psycopg.connect(url) as conn: yield conn
    class AsyncPool:
        @asynccontextmanager
        async def connection(self):
            async with await psycopg.AsyncConnection.connect(url) as conn: yield conn
    monkeypatch.setattr(documents,"sync_pool",SyncPool())
    from db import document_jobs
    monkeypatch.setattr(document_jobs,"sync_pool",SyncPool())
    from embedding import datasets
    monkeypatch.setattr(datasets,"sync_pool",SyncPool())
    from db import attachment_sources
    monkeypatch.setattr(attachment_sources,"sync_pool",SyncPool())
    from interfaces.http import admin
    from interfaces.http.shared import assets as routes
    monkeypatch.setattr(admin,"pool",AsyncPool())
    monkeypatch.setattr(routes,"pool",AsyncPool())
    with psycopg.connect(url) as conn:
        conn.execute("TRUNCATE source,content,crawl_url_state,extraction_review,embedding_dataset,users,notice_push_event RESTART IDENTITY CASCADE")
        sid=conn.execute("INSERT INTO source(code,name,kind) VALUES ('asset-test','Asset test','notice') RETURNING source_id").fetchone()[0]
        category=conn.execute("SELECT category_id FROM category ORDER BY category_id LIMIT 1").fetchone()[0]
        cid=conn.execute("INSERT INTO content(source_id,content_type,url,title,category_id,content) VALUES (%s,'notice','https://example.test/notice','Asset test',%s,'Native text') RETURNING content_id",(sid,category)).fetchone()[0]
    yield url,sid,cid,tmp_path


def asset(raw=None,path=None):
    return {"kind":"attachment_document_image","filename":"정류장.png","source_url":"https://example.test/image",
        "mime_type":"image/png","raw_bytes":raw,"storage_path":str(path) if path else None,
        "extra":{"figure":{"number":1,"marker":"[그림 1 · test]"},"analysis":{"description":"정류장 사진","status":"complete"}}}


def test_manager_preview_and_student_image_use_database_without_cache(database, monkeypatch):
    monkeypatch.setenv("KNU_ADMIN_TOKEN", "asset-test-admin")
    url,_sid,cid,folder=database
    source=folder/"image.png"; source.write_bytes(png())
    original=source.read_bytes()
    documents.insert_assets(cid,[asset(path=source)])
    with psycopg.connect(url) as conn:
        aid,path=conn.execute("SELECT asset_id,storage_path FROM content_asset WHERE content_id=%s",(cid,)).fetchone()
    assert path is None
    source.unlink() # Test-owned cache removal, not any user's original.
    from api.main import app
    client=TestClient(app)
    assert client.get(f"/api/admin/assets/{aid}/preview").status_code==401
    preview=client.get(f"/api/admin/assets/{aid}/preview",headers={"Authorization":"Bearer asset-test-admin"})
    assert preview.status_code==200
    assert base64.b64decode(preview.json()["data_url"].split(",",1)[1])==original
    image=client.get(f"/api/notice-assets/{aid}/content")
    assert image.status_code==200 and image.content==original
    download=client.get(f"/api/admin/assets/{aid}/content",headers={"Authorization":"Bearer asset-test-admin"})
    assert download.status_code==200 and download.content==original
    assert "attachment" in download.headers["content-disposition"]
    storage=client.get("/api/admin/notices/storage",headers={"Authorization":"Bearer asset-test-admin"}).json()
    assert storage["asset_count"]==1 and storage["asset_file_bytes"]==0


def test_identical_recrawl_retains_asset_id_and_failed_replacement_keeps_old(database):
    url,_sid,cid,folder=database
    documents.insert_assets(cid,[asset(png())])
    with psycopg.connect(url) as conn:
        aid=conn.execute("SELECT asset_id FROM content_asset WHERE content_id=%s",(cid,)).fetchone()[0]
    documents.insert_assets(cid,[asset(png())])
    with psycopg.connect(url) as conn:
        assert conn.execute("SELECT asset_id FROM content_asset WHERE content_id=%s",(cid,)).fetchone()[0]==aid
    with pytest.raises(FileNotFoundError):
        documents.insert_assets(cid,[asset(path=folder/"missing.png")])
    with psycopg.connect(url) as conn:
        assert conn.execute("SELECT count(*) FROM content_asset_blob WHERE asset_id=%s",(aid,)).fetchone()[0]==1
        conn.execute("DELETE FROM content WHERE content_id=%s",(cid,))
        assert conn.execute("SELECT count(*) FROM content_asset_blob").fetchone()[0]==0


def test_database_corruption_is_not_served(database, monkeypatch):
    monkeypatch.setenv("KNU_ADMIN_TOKEN", "asset-test-admin")
    url,_sid,cid,_folder=database
    documents.insert_assets(cid,[asset(png())])
    with psycopg.connect(url) as conn:
        aid=conn.execute("SELECT asset_id FROM content_asset").fetchone()[0]
        conn.execute("UPDATE content_asset_blob SET sha256=%s",("0"*64,))
    from api.main import app
    assert TestClient(app).get(f"/api/admin/assets/{aid}/preview",headers={"Authorization":"Bearer asset-test-admin"}).status_code==500


def test_page_source_roundtrip_database_search_mcp_and_original_download(database, monkeypatch):
    import pymupdf
    from extractors.source_document import build_document
    from embedding.embed import prepare_document_chunks
    from api.runtime_settings import load_settings
    from retrieval import hybrid
    from interfaces.mcp import server
    from db.attachment_sources import load_attachment, list_attachments
    url,_sid,cid,_folder = database
    with pymupdf.open() as pdf:
        pdf.new_page().insert_text((40,50),"First page: application instructions and original text")
        pdf.new_page().insert_text((40,50),"Second page: eligibility requirements and original text")
        raw = pdf.tobytes()
    text = "[PDF 1페이지]\nFirst page: application instructions\n\n[PDF 2페이지]\nSecond page: eligibility requirements"
    document = build_document(text, filename="안내.pdf",source_digest=hashlib.sha256(raw).hexdigest(),page_count=2)
    original = {"kind":"attachment_pdf","filename":"안내.pdf","source_url":"https://example.test/file.pdf",
                "raw_bytes":raw,"mime_type":"application/pdf","extracted_text":text,"extra":{"document":document}}
    documents.insert_assets(cid,[original])
    prepared = prepare_document_chunks("장학금", "공지 본문", [{"name":"안내.pdf","text":text,"document":document}],include_provenance=True)
    dim = int(load_settings()["embedding"]["dimension"])
    vector = [1.0]+[0.0]*(dim-1)
    chunks = [(idx,value,vector,kind,name,source) for idx,value,kind,name,source in prepared]
    documents.insert_chunks(cid,chunks)
    listing = list_attachments("https://example.test/notice")
    assert len(listing)==1 and listing[0]["page_count"]==2
    aid = listing[0]["attachment_id"]
    assert load_attachment(aid)["data"]==raw
    found = documents.search_chunks(vector,limit=10,content_ids=[cid],content_type="notice")
    second = next(row for row in found if "Second page" in row[2])
    assert second[19]=="안내.pdf" and second[20]==aid and second[21]["page_start"]==2
    monkeypatch.setattr(hybrid,"embed_query",lambda *_:vector)
    monkeypatch.setattr(hybrid,"search_chunks",lambda *_args,**_kwargs:[second])
    monkeypatch.setattr(hybrid,"rerank_scores",lambda _query,rows:[0.99 for _ in rows])
    async def read():
        tools=await server.mcp.get_tools()
        return (await tools['knu_documents_search'].run({'query':'eligibility','scope':{'type':'document','document_ref':f'knu:document:{cid}'}})).structured_content
    package=asyncio.run(read())
    source = package["evidence_chunks"][0]
    assert source["attachment_id"]==aid and source["source"]["page_start"]==2
    from api.main import app
    client = TestClient(app)
    response = client.get(f"/api/notice-attachments/{aid}/content")
    assert response.status_code==200 and response.content==raw
    image = client.get(f"/api/notice-attachments/{aid}/pages/2/image")
    assert image.status_code==200 and image.content.startswith(b"\x89PNG")
    assert client.get(f"/api/notice-attachments/{aid}/pages/3/image").status_code==404


def test_db_only_export_restore_and_corrupt_restore_rolls_back(database, monkeypatch):
    from db import notice_push
    from tools import notice_transfer
    import subprocess
    import zipfile
    url,sid,cid,folder=database
    notice_url = "https://example.test/notice"
    subscription_id = uuid4()
    unrelated_url = "https://example.test/absent-from-backup"
    documents.insert_assets(cid,[asset(png())])
    with psycopg.connect(url) as conn:
        conn.execute("INSERT INTO users(student_id,name) VALUES ('asset-test-user','Preserved') ON CONFLICT DO NOTHING")
        conn.execute("""
            INSERT INTO notice_push_subscription (subscription_id, account_id, token, notice_scope, departments)
            SELECT %s, preference_account_id, %s, 'all', '{}' FROM users WHERE student_id = 'asset-test-user'
        """, (subscription_id, subscription_id.hex))
        conn.execute("INSERT INTO crawl_url_state(url,source_id,status) VALUES ('https://example.test/pending',%s,'discovered')",(sid,))
        assets.save_checkpoint_files(conn,"https://example.test/pending",{})
        aid=conn.execute("SELECT asset_id FROM content_asset").fetchone()[0]
    archive=folder/"backup.knudata"
    notice_transfer.create_archive(archive)
    with zipfile.ZipFile(archive) as contents:
        assert set(contents.namelist())=={"manifest.json","notices.dump"}
        dump = folder / "notices.dump"
        dump.write_bytes(contents.read("notices.dump"))
    catalog = subprocess.check_output(["pg_restore", "--list", str(dump)], text=True)
    assert "TABLE DATA public notice_push_" not in catalog
    with psycopg.connect(url) as conn:
        conn.execute("DELETE FROM content WHERE content_id=%s",(cid,))
        conn.execute("UPDATE notice_push_event SET matched_at = NULL, content_id = %s WHERE notice_url = %s",
                     (cid + 1000, notice_url))
        # An old event may point at a content ID reused during the import.
        conn.execute("INSERT INTO notice_push_event (notice_url, content_id, matched_at) VALUES (%s, %s, now())",
                     (unrelated_url, cid))
        conn.execute("""
            INSERT INTO notice_push_delivery (notice_url, subscription_id)
            SELECT unnest(%s::text[]), %s
        """, ([notice_url, unrelated_url], subscription_id))
    restored=notice_transfer.restore_archive(archive)
    assert restored["notices"]==1 and restored["assets"]==1
    with psycopg.connect(url) as conn:
        assert assets.verify(*conn.execute("SELECT data,sha256,size_bytes FROM content_asset_blob WHERE asset_id=%s",(aid,)).fetchone())==png()
        assert conn.execute("SELECT name FROM users WHERE student_id='asset-test-user'").fetchone()[0]=="Preserved"
        assert conn.execute("SELECT content_id, matched_at IS NOT NULL FROM notice_push_event WHERE notice_url = %s",
                            (notice_url,)).fetchone() == (cid, True)
        assert conn.execute("SELECT notice_url FROM notice_push_delivery WHERE subscription_id = %s",
                            (subscription_id,)).fetchall() == [(unrelated_url,)]
        assert conn.execute("SELECT token FROM notice_push_subscription WHERE subscription_id = %s",
                            (subscription_id,)).fetchone() == (subscription_id.hex,)
    monkeypatch.setattr(notice_push, "sync_pool", documents.sync_pool)
    deliveries = [(row[0], row[4]) for row in notice_push.claim_deliveries(100) if row[1] == subscription_id]
    assert deliveries == [(unrelated_url, None)]
    bad=folder/"bad.sql"
    bad.write_text("INSERT INTO source(source_id,code,name,kind) VALUES (200,'bad','Bad','notice');\nINSERT INTO category(category_id,name) VALUES (200,'Bad');\nINSERT INTO content(content_id,source_id,content_type,url,title,category_id,content) VALUES (200,200,'notice','https://bad.test','Bad',200,'Bad');\nINSERT INTO content_asset(asset_id,content_id,kind,source_url) VALUES (200,200,'inline_image','https://bad.test/image');\nINSERT INTO content_asset_blob(asset_id,data,sha256,size_bytes) VALUES (200,'data','"+"0"*64+"',4);",encoding="utf-8")
    with pytest.raises(ValueError): notice_transfer.apply_dump(bad,{})
    with psycopg.connect(url) as conn:
        assert conn.execute("SELECT title FROM content WHERE content_id=%s",(cid,)).fetchone()[0]=="Asset test"
        assert conn.execute("SELECT 1 FROM notice_push_event WHERE notice_url = 'https://bad.test'").fetchone() is None
        conn.execute("SET LOCAL search_path TO ''")
        conn.execute("""
            INSERT INTO public.content (source_id, content_type, url, title, category_id, content)
            SELECT source_id, content_type, 'https://example.test/after-restore', title, category_id, content
            FROM public.content WHERE content_id = %s
        """, (cid,))
        assert conn.execute("""
            SELECT matched_at IS NULL FROM public.notice_push_event WHERE notice_url = 'https://example.test/after-restore'
        """).fetchone() == (True,)
        conn.execute("DELETE FROM public.notice_push_event WHERE notice_url = 'https://example.test/after-restore'")
        conn.execute("DELETE FROM public.notice_push_event WHERE notice_url = %s", (unrelated_url,))
        conn.execute("DELETE FROM public.users WHERE student_id = 'asset-test-user'")


def test_review_and_resume_binaries_survive_database_only_transfer(database):
    from tools import notice_transfer
    url,sid,_cid,folder=database
    original=folder/"review.png";original.write_bytes(png())
    review_url="https://example.test/review"
    documents.upsert_extraction_review(sid,{"url":review_url,"title":"Needs review","assets":[asset(path=original)]})
    with psycopg.connect(url) as conn:
        conn.execute("INSERT INTO crawl_url_state(url,source_id,status,checkpoint) VALUES (%s,%s,'collected',%s)",
                     (review_url,sid,psycopg.types.json.Jsonb({"attachment":{"cache_path":str(original)}})))
        assets.save_checkpoint_files(conn,review_url,{"attachment":{"cache_path":str(original)}})
    archive=folder/"review-resume.knudata";notice_transfer.create_archive(archive)
    original.unlink()
    notice_transfer.restore_archive(archive)
    with psycopg.connect(url) as conn:
        assert assets.verify(*conn.execute("SELECT data,sha256,size_bytes FROM extraction_review_asset").fetchone())==png()
        assert conn.execute("SELECT artifact_path FROM extraction_review").fetchone()[0] is None
        checkpoint=conn.execute("SELECT checkpoint FROM crawl_url_state WHERE url=%s",(review_url,)).fetchone()[0]
        restored=assets.restore_checkpoint_files(conn,review_url,checkpoint)
        assert Path(restored["attachment"]["cache_path"]).read_bytes()==png()


def test_legacy_archive_restores_and_migrates_original_without_data_loss(database, monkeypatch):
    from tools import notice_transfer
    url,_sid,cid,folder=database
    subscription_id = uuid4()
    original=folder/"old.png";original.write_bytes(png())
    with psycopg.connect(url) as conn:
        conn.execute("INSERT INTO content_asset(content_id,kind,filename,source_url,storage_path,mime_type) VALUES (%s,'inline_image','old.png','https://example.test/old.png',%s,'image/png')",(cid,str(original)))
        account = conn.execute("""
            INSERT INTO users (student_id, name) VALUES ('asset-old-device', 'Old device') RETURNING preference_account_id
        """).fetchone()[0]
        conn.execute("""
            INSERT INTO notice_push_subscription (subscription_id, account_id, token, notice_scope, departments)
            VALUES (%s, %s, %s, 'all', '{}')
        """, (subscription_id, account, subscription_id.hex))
        conn.execute("""
            INSERT INTO notice_push_delivery (notice_url, subscription_id) VALUES ('https://example.test/notice', %s)
        """, (subscription_id,))
    archive=folder.parent/(folder.name+"-old.knudata")
    run = notice_transfer.run
    with monkeypatch.context() as patch:
        patch.setattr(notice_transfer, "run", lambda args: run([
            arg for arg in args if arg != "--exclude-table-data=public.notice_push_*"
        ]))
        notice_transfer.create_archive(archive,legacy_files=True)
    with psycopg.connect(url) as conn:
        # A notice-only archive cannot recreate the archived subscription's user.
        conn.execute("DELETE FROM users WHERE student_id = 'asset-old-device'")
        conn.execute("DELETE FROM notice_push_event WHERE notice_url = 'https://example.test/notice'")
    restored=notice_transfer.restore_archive(archive)
    assert restored["assets"]==1
    assert original.read_bytes()==png() # Legacy import must not swap/delete existing directories.
    with psycopg.connect(url) as conn:
        assert conn.execute("SELECT storage_path FROM content_asset").fetchone()[0] is None
        assert assets.verify(*conn.execute("SELECT data,sha256,size_bytes FROM content_asset_blob").fetchone())==png()
        assert conn.execute("SELECT 1 FROM notice_push_subscription WHERE subscription_id = %s",
                            (subscription_id,)).fetchone() is None
        assert conn.execute("SELECT 1 FROM notice_push_delivery WHERE subscription_id = %s",
                            (subscription_id,)).fetchone() is None
        assert conn.execute("""
            SELECT matched_at IS NOT NULL FROM notice_push_event WHERE notice_url = 'https://example.test/notice'
        """).fetchone() == (True,)


def test_export_refuses_unpersisted_checkpoint_files(database):
    from tools import notice_transfer
    url,sid,_cid,folder=database
    with psycopg.connect(url) as conn:
        conn.execute("INSERT INTO crawl_url_state(url,source_id,status,checkpoint) VALUES ('https://example.test/missing',%s,'collected',%s)",
                     (sid,psycopg.types.json.Jsonb({"cache_path":str(folder/"missing.png")})))
    with pytest.raises(RuntimeError,match="DB로 이전"):
        notice_transfer.create_archive(folder/"missing.knudata")


def test_partial_checkpoint_migration_detects_and_saves_remaining_file(database):
    from tools.migrate_asset_blobs import ensure_database_assets
    url,sid,_cid,folder=database
    first=folder/"first.png";first.write_bytes(png())
    second=folder/"second.png";second.write_bytes(png())
    pending="https://example.test/partial"
    checkpoint={"first":{"cache_path":str(first)},"second":{"cache_path":str(second)}}
    with psycopg.connect(url) as conn:
        conn.execute("INSERT INTO crawl_url_state(url,source_id,status,checkpoint) VALUES (%s,%s,'collected',%s)",
                     (pending,sid,psycopg.types.json.Jsonb(checkpoint)))
        assets.save_checkpoint_files(conn,pending,{"cache_path":str(first)})
    ensure_database_assets(url)
    with psycopg.connect(url) as conn:
        assert conn.execute("SELECT count(*) FROM crawl_asset_blob WHERE url=%s",(pending,)).fetchone()[0]==2


def test_startup_migrates_once_with_safety_backup(database):
    from tools.migrate_asset_blobs import ensure_database_assets
    url,_sid,cid,folder=database
    original=folder/"old.png";original.write_bytes(png())
    with psycopg.connect(url) as conn:
        conn.execute("INSERT INTO content_asset(content_id,kind,filename,source_url,storage_path,mime_type) VALUES (%s,'inline_image','old.png','https://example.test/old.png',%s,'image/png')",(cid,str(original)))
    ensure_database_assets(url)
    assert original.is_file()
    with psycopg.connect(url) as conn:
        assert conn.execute("SELECT storage_path FROM content_asset").fetchone()[0] is None
        assert conn.execute("SELECT count(*) FROM content_asset_blob").fetchone()[0]==1
    ensure_database_assets(url)


def test_legacy_migration_and_checkpoint_survive_deleted_cache(database):
    from tools.migrate_asset_blobs import migrate_assets
    url,sid,cid,folder=database
    original=folder/"legacy.png";original.write_bytes(png())
    with psycopg.connect(url) as conn:
        conn.execute("INSERT INTO content_asset(content_id,kind,filename,source_url,storage_path,mime_type) VALUES (%s,'inline_image','legacy.png','https://example.test/image',%s,'image/png')",(cid,str(original)))
        conn.execute("INSERT INTO crawl_url_state(url,source_id,status) VALUES ('https://example.test/pending',%s,'discovered')",(sid,))
        assets.save_checkpoint_files(conn,"https://example.test/pending",{"attachment":{"cache_path":str(original)}})
        result=migrate_assets(conn)
        assert result["migrated"]==1
        assert migrate_assets(conn)["migrated"]==0
    original.unlink()
    with psycopg.connect(url) as conn:
        restored=assets.restore_checkpoint_files(conn,"https://example.test/pending",{"attachment":{"cache_path":str(original)}})
        assert Path(restored["attachment"]["cache_path"]).read_bytes()==png()


def test_active_content_cannot_be_served_as_inline_image(database):
    url,_sid,cid,_folder=database
    value=asset(b"<svg onload='alert(1)'/>");value["mime_type"]="image/svg+xml"
    documents.insert_assets(cid,[value])
    with psycopg.connect(url) as conn: aid=conn.execute("SELECT asset_id FROM content_asset").fetchone()[0]
    from api.main import app
    assert TestClient(app).get(f"/api/notice-assets/{aid}/content").status_code==415
