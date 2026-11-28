"""Seed only the dedicated acceptance DB with real extracted image bytes."""
import argparse
import json
import os
from pathlib import Path
from urllib.parse import urlsplit
import psycopg


def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("extraction",type=Path)
    args=parser.parse_args()
    url=os.environ.get("DATABASE_URL","")
    if not urlsplit(url).path.startswith("/knu_asset_test"):
        raise RuntimeError("Dedicated knu_asset_test database required")
    result=json.loads(args.extraction.read_text())["result"]
    from db import documents
    from db.pool import sync_pool
    try:
        with psycopg.connect(url) as conn:
            sid=conn.execute("INSERT INTO source(code,name,kind) VALUES ('ui-fixture','화면 검증','notice') ON CONFLICT(code) DO UPDATE SET name=EXCLUDED.name RETURNING source_id").fetchone()[0]
            conn.execute("DELETE FROM content WHERE source_id=%s",(sid,))
            category=conn.execute("SELECT category_id FROM category ORDER BY category_id LIMIT 1").fetchone()[0]
            cid=conn.execute("INSERT INTO content(source_id,content_type,url,title,category_id,content) VALUES (%s,'notice','https://example.test/ui-fixture','DB 사진 미리보기 검증',%s,%s) RETURNING content_id",(sid,category,result["text"])).fetchone()[0]
        values=[]
        for figure in result["figures"]:
            values.append({"kind":"attachment_document_image","filename":figure["filename"],
                "source_url":"https://example.test/ui-fixture","raw_bytes":Path(figure["storagePath"]).read_bytes(),
                "mime_type":figure.get("mimeType") or "image/png", "order_idx":figure["number"],
                "extra":{"figure":{key:value for key,value in figure.items() if key not in {"analysis","storagePath"}},
                         "analysis":figure["analysis"],"parentAttachment":"복합 테스트.pdf"}})
        documents.insert_assets(cid,values)
        print(json.dumps({"content_id":cid,"database_images":len(values)}))
    finally:
        sync_pool.close()


if __name__=="__main__":main()
