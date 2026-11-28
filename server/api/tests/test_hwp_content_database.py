"""Real original -> attachment route -> DB -> manager/retrieval contracts."""
import os
from pathlib import Path

from bs4 import BeautifulSoup
from fastapi.testclient import TestClient
import psycopg
import pytest

from test_database_assets import database


def test_real_hwp_markdown_survives_database_and_manager_readback(database, monkeypatch):
    source = os.getenv("KNU_HWP_CONTENT_TEST_FILE")
    if not source:
        pytest.skip("KNU_HWP_CONTENT_TEST_FILE: real HWP sample required")
    from extractors import attachments
    from embedding.embed import prepare_document_chunks
    from embedding.search_inputs import projections
    from db import documents
    from api.runtime_settings import load_settings
    from api.main import app

    dsn, _, cid, folder = database
    data = Path(source).read_bytes()
    monkeypatch.setattr(attachments, "_download", lambda *_: data)
    monkeypatch.setattr(attachments, "_document_assets_root", lambda: folder)
    monkeypatch.setattr(attachments, "_figure_analyzer", lambda: None)  # no inference in storage test
    monkeypatch.setenv("KNU_ADMIN_TOKEN", "hwp-content-test")
    _, meta = attachments.attachment_to_text({"filename": "guide.hwp", "download_url": "https://example.test/guide.hwp"}, object())
    text, document = meta["extracted_text"], meta["document"]
    assert document["content_format"] == "markdown"
    assert len(BeautifulSoup(text, "html.parser").find_all("table")) == 5
    assert '"char_range"' not in text
    values = [{"kind": "attachment_hwp", "filename": "guide.hwp", "raw_bytes": data,
               "source_url": "https://example.test/guide.hwp", "extracted_text": text,
               "extra": {"document": document}}]
    for index, asset in enumerate(meta["derived_assets"], 1):
        values.append({**asset, "order_idx": index, "source_url": "https://example.test/guide.hwp",
                       "extra": {"figure": asset.get("figure"), "analysis": asset.get("analysis")}})
    documents.insert_assets(cid, values)
    prepared = prepare_document_chunks("검증 공지", "", [{"name": "guide.hwp", "text": text, "document": document}],
                                       include_provenance=True)
    # Vectors below are fixtures: exercise storage/binding, not model accuracy.
    dimension = int(load_settings()["embedding"]["dimension"])
    vector = [1.0] + [0.0] * (dimension - 1)
    rows = []
    for index, content, kind, name, provenance in prepared:
        segments = [{"content": p["content"], "embedding_text": p["embedding_text"],
                     "source": p["source"], "embedding": vector}
                    for p in projections(content, name)]
        rows.append((index, content, vector, kind, name, {**provenance, "_search_segments": segments}))
    documents.insert_chunks(cid, rows)
    with psycopg.connect(dsn) as conn:
        original = conn.execute("SELECT asset_id,extracted_text,extra FROM content_asset WHERE content_id=%s AND kind='attachment_hwp'", (cid,)).fetchone()
        assert original[1] == text and original[2]["document"]["content_format"] == "markdown"
        assert conn.execute("SELECT data FROM content_asset_blob WHERE asset_id=%s", (original[0],)).fetchone()[0] == data
        chunks = conn.execute("SELECT content,source_asset_id,provenance FROM content_chunk WHERE content_id=%s ORDER BY chunk_idx", (cid,)).fetchall()
        assert len(chunks) == len(prepared)
        assert all(c[1] == original[0] and c[2]["page_start"] is not None for c in chunks)
        assert all(c[0].count("<table>") == c[0].count("</table>") for c in chunks)
        figure_spans = [s for c in chunks for s in c[2]["spans"] if s.get("figure_marker")]
        assert figure_spans and all(s.get("figure_asset_id") for s in figure_spans)
        views = conn.execute("SELECT embedding_text FROM content_chunk_search s JOIN content_chunk c ON c.chunk_id=s.parent_chunk_id WHERE c.content_id=%s", (cid,)).fetchall()
        assert views and all('"char_range"' not in v[0] and '"cells"' not in v[0] for v in views)
    with TestClient(app) as client:
        result = client.get(f"/api/admin/notices/{cid}", headers={"Authorization": "Bearer hwp-content-test"})
        assert result.status_code == 200
        stored = next(a for a in result.json()["assets"] if a["kind"] == "attachment_hwp")
        assert stored["extracted_text"] == text and stored["extra"]["document"]["content_format"] == "markdown"
        downloaded = client.get(f"/api/notice-attachments/{original[0]}/content")
        assert downloaded.status_code == 200 and downloaded.content == data
