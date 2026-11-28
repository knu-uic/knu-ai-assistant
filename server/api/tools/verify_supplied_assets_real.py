"""Persist real supplied-file evidence only in a dedicated acceptance DB.

Exercise the actual manager preview/student content routes with filesystem
fallback forbidden. No originals, user settings or production data are changed.
"""
import argparse
import base64
import hashlib
import json
import os
from contextlib import asynccontextmanager
from pathlib import Path
from unittest.mock import patch
from urllib.parse import urlsplit

import psycopg
from fastapi import FastAPI
from fastapi.testclient import TestClient


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("reports", nargs="+", type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--backup-roundtrip", action="store_true")
    args = parser.parse_args()
    url = os.environ.get("DATABASE_URL", "")
    if urlsplit(url).path != "/knu_asset_test_supplied":
        raise RuntimeError("Only knu_asset_test_supplied is allowed")
    from db import assets, documents
    from db.pool import sync_pool
    from interfaces.http import admin
    from interfaces.http.shared import assets as student_routes

    class DirectPool:
        @asynccontextmanager
        async def connection(self):
            async with await psycopg.AsyncConnection.connect(url) as conn:
                yield conn

    app = FastAPI()
    app.include_router(admin.router, prefix="/api")
    app.include_router(student_routes.router, prefix="/api")
    output = []
    try:
        for report_path in args.reports:
            report = json.loads(report_path.read_text(encoding="utf-8"))
            source = Path(report["source"])
            result = report.get("result") or report["meta"]
            derived = result.get("derived_assets") or []
            raw = source.read_bytes()
            identity = hashlib.sha256(raw).hexdigest()
            source_url = f"https://example.test/supplied/{identity}"
            with psycopg.connect(url) as conn:
                sid = conn.execute("INSERT INTO source(code,name,kind) VALUES ('supplied-test','Supplied tests','notice') ON CONFLICT(code) DO UPDATE SET name=EXCLUDED.name RETURNING source_id").fetchone()[0]
                category = conn.execute("SELECT category_id FROM category ORDER BY category_id LIMIT 1").fetchone()[0]
                cid = conn.execute("INSERT INTO content(source_id,content_type,url,title,category_id,content) VALUES (%s,'notice',%s,%s,%s,%s) ON CONFLICT(url) DO UPDATE SET content=EXCLUDED.content RETURNING content_id",
                                   (sid, source_url, source.name, category, report.get("text") or result.get("text") or "")).fetchone()[0]
            values = [{"kind": "attachment", "filename": source.name, "source_url": source_url,
                       "raw_bytes": raw, "mime_type": "application/pdf" if source.suffix == ".pdf" else "application/x-hwp", "order_idx": 0}]
            for index, child in enumerate(derived, 1):
                binary = Path(child["storage_path"]).read_bytes()
                values.append({"kind": child.get("kind") or "attachment_document_image", "filename": child.get("filename"),
                               "source_url": source_url, "raw_bytes": binary,
                               "mime_type": child.get("mime_type") or "application/octet-stream", "order_idx": index,
                               "sha256": child.get("sha256"), "extracted_text": (child.get("analysis") or {}).get("searchText", ""),
                               "extra": {key: value for key, value in child.items() if key not in {"storage_path", "raw_bytes"}}})
            documents.insert_assets(cid, values)
            with psycopg.connect(url) as conn:
                rows = conn.execute("SELECT a.asset_id,a.order_idx,a.storage_path,a.mime_type,b.data,b.sha256,b.size_bytes FROM content_asset a JOIN content_asset_blob b USING(asset_id) WHERE content_id=%s ORDER BY order_idx", (cid,)).fetchall()
            assert len(rows) == len(values)
            previews = 0
            with patch.object(admin, "pool", DirectPool()), patch.object(student_routes, "pool", DirectPool()), \
                 patch.object(assets, "resolve_asset_path", side_effect=AssertionError("Filesystem fallback forbidden")), \
                 TestClient(app) as client:
                for aid, index, cache_path, mime, binary, digest, size in rows:
                    expected = values[index]["raw_bytes"]
                    assert cache_path is None
                    assert assets.verify(binary, digest, size) == expected
                    download = client.get(f"/api/admin/assets/{aid}/content")
                    assert download.status_code == 200 and download.content == expected
                    if mime in assets.RASTER_MIMES:
                        preview = client.get(f"/api/admin/assets/{aid}/preview")
                        assert preview.status_code == 200
                        assert base64.b64decode(preview.json()["data_url"].split(",", 1)[1]) == expected
                        image = client.get(f"/api/notice-assets/{aid}/content")
                        assert image.status_code == 200 and image.content == expected
                        previews += 1
            summary = {"source": str(source), "content_id": cid, "assets": len(rows), "images_previewed": previews,
                       "all_hashes_match": True, "filesystem_fallback_forbidden": True,
                       "asset_ids": [row[0] for row in rows], "database_bytes": sum(row[-1] for row in rows)}
            output.append(summary)
            print(json.dumps(summary, ensure_ascii=False), flush=True)
        final = output
        if args.backup_roundtrip:
            from tools import notice_transfer
            def fingerprint():
                with psycopg.connect(url) as conn:
                    rows = conn.execute("SELECT asset_id,data,sha256,size_bytes FROM content_asset_blob ORDER BY asset_id").fetchall()
                return [(aid, hashlib.sha256(assets.verify(raw, digest, size)).hexdigest(), size) for aid, raw, digest, size in rows]
            before = fingerprint()
            archive = args.output.with_suffix(".knudata")
            saved = notice_transfer.create_archive(archive)
            restored = notice_transfer.restore_archive(archive)
            assert fingerprint() == before
            final = {"files": output, "backup_roundtrip": {"archive": str(archive), "saved": saved, "restored": restored,
                     "all_restored_hashes_and_ids_match": True, "verified_blobs": len(before)}}
            print(json.dumps(final["backup_roundtrip"], ensure_ascii=False), flush=True)
        args.output.write_text(json.dumps(final, ensure_ascii=False, indent=2), encoding="utf-8")
    finally:
        sync_pool.close()


if __name__ == "__main__":
    main()
