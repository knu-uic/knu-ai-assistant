"""Export and restore portable KNU notice-only archives."""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import tempfile
import zipfile
from datetime import datetime, timezone
from pathlib import Path

import psycopg
from psycopg import sql


FORMAT = "knu-notice-data"
VERSION = 3
TABLE_PATTERNS = (
    "public.source*",
    "public.content*",
    "public.notice*",
    "public.academic_document*",
    "public.category*",
    "public.topic*",
    "public.embedding_dataset*",
    "public.crawl_url_state*",
    "public.crawl_run_state*",
    "public.crawl_asset_blob*",
    "public.document_analysis_job*",
    "public.document_analysis_page*",
    "public.extraction_review*",
)
NOTICE_PUSH_TABLES = (
    "notice_push_subscription",
    "notice_push_event",
    "notice_push_delivery",
)
TRUNCATE_SQL = """
TRUNCATE TABLE
    crawl_run_state,
    crawl_url_state,
    extraction_review,
    embedding_dataset,
    content,
    source,
    category,
    topic
RESTART IDENTITY CASCADE;
"""


def database_url() -> str:
    value = os.getenv("DATABASE_URL", "").strip()
    if not value:
        from db.schema import DB_URL
        value=DB_URL
    return value


def asset_root() -> Path:
    value = os.getenv("DOCUMENT_ASSETS_ROOT") or os.getenv("HWP_ASSETS_ROOT")
    if not value:
        from api.asset_files import ASSETS_ROOT
        return ASSETS_ROOT.resolve()
    return Path(value).expanduser().resolve()


def run(command: list[str]) -> None:
    completed = subprocess.run(command, text=True, capture_output=True)
    if completed.returncode:
        detail = (completed.stderr or completed.stdout).strip()
        raise RuntimeError(f"{Path(command[0]).name} failed: {detail}")


def counts(connection=None) -> dict[str, int]:
    if connection is None:
        with psycopg.connect(database_url()) as opened:
            return counts(opened)
    else:
        with connection.cursor() as cursor:
            result = {}
            for key, table in (
                ("notices", "content"),
                ("assets", "content_asset"),
                ("chunks", "content_chunk"),
                ("datasets", "embedding_dataset"),
            ):
                cursor.execute(f"SELECT count(*) FROM {table}")
                result[key] = int(cursor.fetchone()[0])
            return result


def create_archive(destination: Path, *, legacy_files: bool = False) -> dict:
    destination = destination.expanduser().resolve()
    destination.parent.mkdir(parents=True, exist_ok=True)
    # Legacy v2 is used only for the safety backup before migration.
    root = asset_root() if legacy_files else None
    with psycopg.connect(database_url()) as snapshot, tempfile.TemporaryDirectory(prefix="knu-notice-export-") as temporary:
        # Counts, legacy checks and pg_dump see exactly the same committed
        # state, even if another crawler commits while this export is running.
        snapshot.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY")
        snapshot_id = snapshot.execute("SELECT pg_export_snapshot()").fetchone()[0]
        if not legacy_files:
            missing = snapshot.execute("""SELECT count(*) FROM content_asset a WHERE a.storage_path IS NOT NULL
                AND NOT EXISTS (SELECT 1 FROM content_asset_blob b WHERE b.asset_id=a.asset_id)""").fetchone()[0]
            reviews = snapshot.execute("SELECT count(*) FROM extraction_review WHERE artifact_path IS NOT NULL").fetchone()[0]
            from db.assets import file_paths
            for url, checkpoint in snapshot.execute("SELECT url,checkpoint FROM crawl_url_state WHERE checkpoint IS NOT NULL"):
                registered = {row[0] for row in snapshot.execute("SELECT original_path FROM crawl_asset_blob WHERE url=%s",(url,)).fetchall()}
                if any(path not in registered for path in file_paths(checkpoint)):
                    missing += 1
            if missing or reviews:
                raise RuntimeError("이전 파일 자산을 DB로 이전한 뒤 DB-only 내보내기를 실행하세요.")
        staging = Path(temporary)
        dump = staging / ("notices.sql" if legacy_files else "notices.dump")
        command = [
            "pg_dump",
            f"--dbname={database_url()}",
            f"--snapshot={snapshot_id}",
            "--data-only",
            "--inserts",
            "--column-inserts",
            "--on-conflict-do-nothing",
            "--no-owner",
            "--no-privileges",
            "--exclude-table-data=public.notice_push_*",
            f"--file={dump}",
        ]
        for pattern in TABLE_PATTERNS:
            command.append(f"--table={pattern}")
        if not legacy_files:
            command.append("--format=custom")
        run(command)

        manifest = {
            "format": FORMAT,
            "version": 2 if legacy_files else VERSION,
            "created_at": datetime.now(timezone.utc).isoformat(),
            "storage": "filesystem" if legacy_files else "postgresql",
            "asset_root": str(root) if root else None,
            "counts": counts(snapshot),
        }
        (staging / "manifest.json").write_text(
            json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8"
        )
        temporary_archive = destination.with_name(f".{destination.name}.partial")
        temporary_archive.unlink(missing_ok=True)
        try:
            with zipfile.ZipFile(
                temporary_archive, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6
            ) as archive:
                archive.write(staging / "manifest.json", "manifest.json")
                archive.write(dump, dump.name)
                if root and root.is_dir():
                    for path in root.rglob("*"):
                        if path.is_file():
                            archive.write(path, Path("assets") / path.relative_to(root))
            temporary_archive.replace(destination)
        finally:
            temporary_archive.unlink(missing_ok=True)
    return {"path": str(destination), **manifest["counts"]}


def safe_extract(archive: zipfile.ZipFile, destination: Path) -> None:
    root = destination.resolve()
    for item in archive.infolist():
        target = (destination / item.filename).resolve()
        if root != target and root not in target.parents:
            raise RuntimeError("Backup contains an unsafe path")
    archive.extractall(destination)


def sql_literal(value: str) -> str:
    if "\0" in value:
        raise RuntimeError("Backup contains an invalid asset path")
    return "'" + value.replace("'", "''") + "'"


def skip_archived_notice_push(conn) -> None:
    """Ignore operational push rows included by older notice archives."""
    conn.execute("""
        CREATE FUNCTION pg_temp.skip_archived_notice_push()
        RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RETURN NULL; END; $$
    """)
    for table in NOTICE_PUSH_TABLES:
        conn.execute(sql.SQL("""
            CREATE TRIGGER skip_archived_notice_push BEFORE INSERT ON public.{}
            FOR EACH ROW EXECUTE FUNCTION pg_temp.skip_archived_notice_push()
        """).format(sql.Identifier(table)))


def mark_restored_notices_handled(conn) -> None:
    for table in NOTICE_PUSH_TABLES:
        conn.execute(sql.SQL("DROP TRIGGER skip_archived_notice_push ON public.{}").format(sql.Identifier(table)))
    conn.execute("""
        INSERT INTO public.notice_push_event AS event (notice_url, content_id, matched_at)
        SELECT url, content_id, now() FROM public.content WHERE content_type = 'notice'
        ON CONFLICT (notice_url) DO UPDATE SET
            content_id = EXCLUDED.content_id,
            matched_at = COALESCE(event.matched_at, EXCLUDED.matched_at)
        WHERE event.content_id IS DISTINCT FROM EXCLUDED.content_id OR event.matched_at IS NULL
    """)
    conn.execute("""
        DELETE FROM public.notice_push_delivery AS delivery
        USING public.content AS notice
        WHERE notice.content_type = 'notice' AND delivery.notice_url = notice.url
    """)


def apply_dump(dump: Path, manifest: dict, *, migrate_legacy=False, legacy_root=None) -> None:
    """Import INSERT SQL and verify payloads before committing replacement data."""
    from db.assets import verify
    from tools.migrate_asset_blobs import migrate_assets
    # pg_dump's random \restrict guards belong to psql, not SQL. No COPY is
    # emitted by our --inserts archives. Reject all other client directives.
    lines=[]
    for line in dump.read_text(encoding="utf-8").splitlines(keepends=True):
        if line.startswith("\\restrict ") or line.startswith("\\unrestrict "):
            continue
        if line.startswith("\\"):
            raise RuntimeError("지원하지 않는 SQL 덤프 명령입니다.")
        lines.append(line)
    with psycopg.connect(database_url()) as conn:
        conn.execute("SET LOCAL search_path TO public")
        conn.execute(TRUNCATE_SQL)
        has_notice_push = conn.execute("SELECT to_regclass('public.notice_push_event') IS NOT NULL").fetchone()[0]
        if has_notice_push:
            skip_archived_notice_push(conn)
        conn.execute("".join(lines), prepare=False)
        conn.execute("SET LOCAL search_path TO public")
        if has_notice_push:
            mark_restored_notices_handled(conn)
        if migrate_legacy:
            resolver=None
            if legacy_root is not None:
                root=Path(legacy_root).resolve()
                def resolver(name):
                    path=Path(name).resolve()
                    if root not in path.parents:
                        raise ValueError("이전 백업에 허용되지 않은 원본 경로가 있습니다.")
                    return path
            migrate_assets(conn,resolve_path=resolver)
        for table in ("content_asset_blob","extraction_review_asset","crawl_asset_blob"):
            with conn.cursor(name="verify_"+table) as cursor:
                cursor.itersize = 1
                cursor.execute(f"SELECT data,sha256,size_bytes FROM {table} WHERE data IS NOT NULL")
                for row in cursor:
                    verify(*row)
        with conn.cursor(name="verify_document_work") as cursor:
            cursor.itersize = 1
            cursor.execute("SELECT source_data,source_sha256,view_data,render_info FROM document_analysis_job")
            for raw, digest, view, info in cursor:
                verify(raw, digest, len(raw))
                if view is not None:
                    verify(view, (info or {}).get("view_sha256"), len(view))
        conn.execute("""UPDATE document_analysis_job SET state='queued',lease_token=NULL,lease_until=NULL
            WHERE state='processing'""")
        for key,table in (("notices","content"),("assets","content_asset"),("chunks","content_chunk"),("datasets","embedding_dataset")):
            expected=manifest.get("counts",{}).get(key)
            if expected is not None and conn.execute(f"SELECT count(*) FROM {table}").fetchone()[0] != expected:
                raise RuntimeError(f"백업 복원 건수 검증 실패: {key}")
        conn.commit()


def restore_archive(source: Path) -> dict:
    source = source.expanduser().resolve()
    with tempfile.TemporaryDirectory(prefix="knu-notice-import-") as temporary:
        staging = Path(temporary)
        with zipfile.ZipFile(source) as archive:
            safe_extract(archive, staging)
        manifest = json.loads((staging / "manifest.json").read_text(encoding="utf-8"))
        if manifest.get("format") != FORMAT or manifest.get("version") not in {2,VERSION}:
            raise RuntimeError("지원하지 않는 KNU 공지 데이터 파일입니다.")
        db_only = manifest["version"] == VERSION
        dump = staging / ("notices.dump" if db_only else "notices.sql")
        if not dump.is_file():
            raise RuntimeError("공지 데이터 덤프가 없습니다.")

        existing = counts()
        safety_backup = None
        if existing["notices"]:
            stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
            safety_path = (
                asset_root().parent
                / "backups"
                / f"KNU-Notices-before-import-{stamp}.knudata"
            )
            safety_backup = create_archive(safety_path,legacy_files=True)["path"]

        if db_only:
            sql_dump=staging/"data.sql"
            run(["pg_restore","--data-only",f"--file={sql_dump}",str(dump)])
            # SQL insert dump keeps existing trigger-based subtype inserts safe;
            # all replacement writes are one transaction, no directory swapping.
            apply_dump(sql_dump,manifest)
            return {"path":str(source),"safety_backup":safety_backup,"storage":"postgresql",**counts()}

        imported_assets = staging / "assets"
        old_root = str(manifest.get("asset_root") or "")
        # Read legacy files from an isolated extraction directory. Never swap,
        # overwrite or delete the user's existing asset/cache directories.
        imported_assets.mkdir(exist_ok=True)

        combined = staging / "restore.sql"
        with combined.open("wb") as output:
            output.write(dump.read_bytes())
            if old_root:
                old_value = sql_literal(old_root)
                new_value = sql_literal(str(imported_assets))
                start = len(old_root) + 1
                old_json=sql_literal(json.dumps(old_root,ensure_ascii=False)[1:-1])
                new_json=sql_literal(json.dumps(str(imported_assets),ensure_ascii=False)[1:-1])
                output.write(
                    f"""
UPDATE public.content_asset
SET storage_path = {new_value} || substring(storage_path FROM {start})
WHERE left(storage_path,{len(old_root)}) = {old_value};
UPDATE public.extraction_review
SET artifact_path = {new_value} || substring(artifact_path FROM {start})
WHERE left(artifact_path,{len(old_root)}) = {old_value};
UPDATE public.crawl_url_state
SET checkpoint = replace(checkpoint::text,{old_json},{new_json})::jsonb
WHERE checkpoint IS NOT NULL;
""".encode("utf-8")
                )

        apply_dump(combined,manifest,migrate_legacy=True,legacy_root=imported_assets)

        return {"path": str(source), "safety_backup": safety_backup, **counts()}


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=("export", "import"))
    parser.add_argument("path", type=Path)
    args = parser.parse_args()
    result = create_archive(args.path) if args.mode == "export" else restore_archive(args.path)
    print(json.dumps(result, ensure_ascii=False))


if __name__ == "__main__":
    main()
