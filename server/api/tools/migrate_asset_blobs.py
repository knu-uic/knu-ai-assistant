"""Idempotent DB-only asset migration; never deletes a source file."""
from __future__ import annotations
import argparse
import json
from pathlib import Path
import psycopg


def migrate_assets(conn, *, resolve_path=None):
    from api.asset_files import resolve_asset_path
    from db.assets import verify, save_checkpoint_files, payload
    resolve_path=resolve_path or resolve_asset_path
    migrated = 0
    missing = []
    rows = conn.execute("""SELECT a.asset_id,a.storage_path FROM content_asset a
        WHERE a.storage_path IS NOT NULL AND NOT EXISTS (SELECT 1 FROM content_asset_blob b WHERE b.asset_id=a.asset_id)
        ORDER BY a.asset_id FOR UPDATE OF a""").fetchall()
    for asset_id,name in rows:
        path = resolve_path(name)
        if not path.is_file():
            missing.append({"asset_id":asset_id,"filename":path.name})
            continue
        raw,digest = payload({"storage_path":str(path)},resolve_path=resolve_path)
        conn.execute("INSERT INTO content_asset_blob(asset_id,data,sha256,size_bytes) VALUES (%s,%s,%s,%s)",(asset_id,raw,digest,len(raw)))
        saved = conn.execute("SELECT data,sha256,size_bytes FROM content_asset_blob WHERE asset_id=%s",(asset_id,)).fetchone()
        verify(*saved)
        conn.execute("UPDATE content_asset SET storage_path=NULL WHERE asset_id=%s",(asset_id,))
        migrated += 1
    # Preserve the registered original of old review-only documents too.
    for review_id,name in conn.execute("SELECT id,artifact_path FROM extraction_review WHERE artifact_path IS NOT NULL FOR UPDATE").fetchall():
        path = resolve_path(name)
        if not path.is_file():
            missing.append({"review_id":review_id,"filename":path.name})
            continue
        raw,digest = payload({"storage_path":str(path)},resolve_path=resolve_path)
        conn.execute("""INSERT INTO extraction_review_asset(review_id,order_idx,metadata,data,sha256,size_bytes)
            VALUES (%s,0,%s,%s,%s,%s) ON CONFLICT (review_id,order_idx) DO NOTHING""",
            (review_id,json.dumps({"filename":path.name,"kind":"legacy_review_original"}),raw,digest,len(raw)))
        saved = conn.execute("SELECT data,sha256,size_bytes FROM extraction_review_asset WHERE review_id=%s AND order_idx=0",(review_id,)).fetchone()
        verify(*saved)
        if saved[1] != digest:
            raise ValueError("기존 검토 자산이 이전할 원본과 다릅니다.")
        conn.execute("UPDATE extraction_review SET artifact_path=NULL WHERE id=%s",(review_id,))
    for url,checkpoint in conn.execute("SELECT url,checkpoint FROM crawl_url_state WHERE checkpoint IS NOT NULL").fetchall():
        save_checkpoint_files(conn,url,checkpoint,resolve_path=resolve_path)
    for url,name in pending_checkpoint_files(conn):
        missing.append({"checkpoint_url":url,"filename":Path(name).name})
    if missing:
        raise RuntimeError("원본 없는 자산은 이전 완료로 처리하지 않습니다: "+json.dumps(missing,ensure_ascii=False))
    return {"migrated":migrated,"missing":missing,"source_files_deleted":False}


def pending_checkpoint_files(conn):
    from db.assets import file_paths
    missing=[]
    for url,checkpoint in conn.execute("SELECT url,checkpoint FROM crawl_url_state WHERE checkpoint IS NOT NULL").fetchall():
        registered={row[0] for row in conn.execute("SELECT original_path FROM crawl_asset_blob WHERE url=%s",(url,)).fetchall()}
        missing.extend((url,name) for name in set(file_paths(checkpoint)) if name not in registered)
    return missing


def ensure_database_assets(database_url):
    """Upgrade old registrations once, under a cross-process lock and backup."""
    from api.asset_files import ASSETS_ROOT
    from tools.notice_transfer import create_archive
    from datetime import datetime
    with psycopg.connect(database_url) as conn:
        conn.execute("SELECT pg_advisory_lock(756920020)")
        pending=conn.execute("""SELECT count(*) FROM content_asset a WHERE storage_path IS NOT NULL
            AND NOT EXISTS(SELECT 1 FROM content_asset_blob b WHERE b.asset_id=a.asset_id)""").fetchone()[0]
        reviews=conn.execute("SELECT count(*) FROM extraction_review WHERE artifact_path IS NOT NULL").fetchone()[0]
        if not pending and not reviews and not pending_checkpoint_files(conn):
            return
        backup=ASSETS_ROOT.parent/"backups"/("before-database-assets-"+datetime.now().strftime("%Y%m%d-%H%M%S-%f")+".knudata")
        create_archive(backup,legacy_files=True)
        migrate_assets(conn)
        conn.commit()
        print(f"✅ 첨부 파일 DB 이전 완료 ({pending}건). 이전 원본은 삭제하지 않았습니다. 백업: {backup.name}")


def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("--apply",action="store_true")
    parser.add_argument("--manager-data-root",type=Path)
    args=parser.parse_args()
    import os
    import subprocess
    from datetime import datetime
    if args.manager_data_root:
        from urllib.parse import quote
        root=args.manager_data_root.expanduser().resolve()
        secrets=json.loads((root/"config/runtime-secrets.json").read_text())
        ports_path=root/"config/runtime-ports.json"
        ports=json.loads(ports_path.read_text()) if ports_path.is_file() else {}
        os.environ["DATABASE_URL"]=f"postgresql://knu:{quote(secrets['postgres_password'],safe='')}@127.0.0.1:{ports.get('postgres',55433)}/knu"
        os.environ["DOCUMENT_ASSETS_ROOT"]=str(root/"assets")
        os.environ["KNU_MANAGER_SETTINGS_PATH"]=str(root/"runtime-settings.json")
        os.environ.setdefault("EMBEDDING_DIM","1024")
        if args.apply:
            backup=root/"backups"/("before-database-assets-"+datetime.now().strftime("%Y%m%d-%H%M%S"))
            backup.mkdir(parents=True,exist_ok=False)
            subprocess.run(["pg_dump","--format=custom","--no-owner",f"--dbname={os.environ['DATABASE_URL']}",f"--file={backup/'database.dump'}"],check=True,capture_output=True)
            from tools.notice_transfer import create_archive
            create_archive(backup/"notices-and-legacy-files.knudata",legacy_files=True)
            print(json.dumps({"safety_backup":str(backup)},ensure_ascii=False),flush=True)
    from db.schema import DB_URL
    if args.apply:
        from db.schema import init_db
        init_db(migrate_legacy_assets=False)
    with psycopg.connect(DB_URL) as conn:
        if not args.apply:
            row=conn.execute("SELECT count(*) FROM content_asset WHERE storage_path IS NOT NULL").fetchone()
            print(json.dumps({"pending_assets":row[0],"mode":"read-only"}))
            return
        result=migrate_assets(conn)
        conn.commit()
    print(json.dumps(result,ensure_ascii=False))


if __name__ == "__main__": main()
