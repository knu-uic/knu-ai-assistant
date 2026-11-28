"""PostgreSQL is authoritative; filesystem paths are legacy or working cache."""
from __future__ import annotations

import hashlib
import tempfile
from pathlib import Path

from api.asset_files import resolve_asset_path, ASSETS_ROOT

PATH_KEYS = {"storage_path", "storagePath", "sourceImage", "cache_path", "original_path", "markdown_path", "structure_path", "converted_hwpx_path"}
MAX_ASSET_BYTES = 1_000_000_000
RASTER_MIMES = {"image/png", "image/jpeg", "image/gif", "image/bmp", "image/webp"}


def payload(asset: dict, *, resolve_path=resolve_asset_path) -> tuple[bytes, str] | None:
    raw = asset.get("raw_bytes")
    if raw is None and asset.get("storage_path"):
        path = resolve_path(str(asset["storage_path"]))
        if not path.is_file():
            raise FileNotFoundError(f"자산 원본이 없습니다: {path.name}")
        if path.stat().st_size >= MAX_ASSET_BYTES:
            raise ValueError("DB 자산은 파일당 1GB 미만이어야 합니다.")
        raw = path.read_bytes()
    if raw is None:
        return None  # Explicit link-only/unsupported download, never a fake empty file.
    raw = bytes(raw)
    if len(raw) >= MAX_ASSET_BYTES:
        raise ValueError("DB 자산은 파일당 1GB 미만이어야 합니다.")
    digest = hashlib.sha256(raw).hexdigest()
    expected = asset.get("sha256") or (asset.get("extra") or {}).get("sha256")
    if expected and expected != digest:
        raise ValueError("자산 원본 SHA-256이 추출 결과와 일치하지 않습니다.")
    return raw, digest


def insert_blob(conn, asset_id, binary):
    if binary is not None:
        raw, digest = binary
        conn.execute("INSERT INTO content_asset_blob(asset_id,data,sha256,size_bytes) VALUES (%s,%s,%s,%s)",
                     (asset_id, raw, digest, len(raw)))


def file_paths(value):
    if isinstance(value, list):
        for child in value:
            yield from file_paths(child)
    elif isinstance(value, dict):
        for key, child in value.items():
            if key in PATH_KEYS and isinstance(child, str) and child:
                yield child
            else:
                yield from file_paths(child)


def save_checkpoint_files(conn, url, value, *, resolve_path=resolve_asset_path):
    for name in dict.fromkeys(file_paths(value)):
        path = resolve_path(name)
        if not path.is_file():
            # Restored metadata may contain old cache paths, but existing DB
            # copies must remain. Required final assets fail in payload().
            continue
        raw, digest = payload({"storage_path": str(path)},resolve_path=resolve_path)
        conn.execute("""INSERT INTO crawl_asset_blob(url,original_path,data,sha256,size_bytes)
            VALUES (%s,%s,%s,%s,%s) ON CONFLICT (url,original_path) DO UPDATE
            SET data=EXCLUDED.data,sha256=EXCLUDED.sha256,size_bytes=EXCLUDED.size_bytes
            WHERE crawl_asset_blob.sha256 <> EXCLUDED.sha256""", (url,name,raw,digest,len(raw)))


def restore_checkpoint_files(conn, url, value):
    mapping = {}
    import uuid
    with conn.cursor(name="restore_assets_" + uuid.uuid4().hex) as cursor:
        cursor.itersize = 1
        cursor.execute("SELECT original_path,data,sha256,size_bytes FROM crawl_asset_blob WHERE url=%s", (url,))
        for old, raw, digest, size in cursor:
            raw = bytes(raw)
            if len(raw) != size or hashlib.sha256(raw).hexdigest() != digest:
                raise ValueError("크롤링 재개 자산 무결성 검증 실패")
            folder = ASSETS_ROOT/"checkpoint-cache"/hashlib.sha256(url.encode()).hexdigest()/digest
            folder.mkdir(parents=True,exist_ok=True)
            name = Path(old.replace("\\","/")).name
            if name in {"", ".", ".."} or ":" in name:
                raise ValueError("안전하지 않은 재개 자산 파일명")
            target = folder/name
            # Only fresh task-owned cache paths; never overwrite old locations.
            with tempfile.NamedTemporaryFile(dir=folder,delete=False) as output:
                temporary = Path(output.name)
                output.write(raw)
            temporary.replace(target)
            mapping[old] = str(target)
    def replace(item):
        if isinstance(item,list): return [replace(child) for child in item]
        if isinstance(item,dict): return {key: mapping.get(child,child) if key in PATH_KEYS and isinstance(child,str) else replace(child) for key,child in item.items()}
        return item
    return replace(value)


def verify(raw, digest, size):
    raw = bytes(raw)
    if len(raw) != size or hashlib.sha256(raw).hexdigest() != digest:
        raise ValueError("DB 자산 무결성 검증 실패")
    return raw


async def read_asset(conn, asset_id, *, images_only=False):
    row = await (await conn.execute("""SELECT a.storage_path,a.mime_type,a.filename,b.data,b.sha256,b.size_bytes
        FROM content_asset a LEFT JOIN content_asset_blob b USING(asset_id) WHERE a.asset_id=%s""",(asset_id,))).fetchone()
    from fastapi import HTTPException
    if not row:
        raise HTTPException(404,"저장된 자산을 찾을 수 없습니다.")
    path,mime,name,raw,digest,size = row
    if images_only and str(mime or "").lower() not in RASTER_MIMES:
        raise HTTPException(415,"이미지 자산이 아닙니다.")
    if raw is None:
        # Read-only transition support; new writes never depend on this path.
        if not path or not resolve_asset_path(path).is_file():
            raise HTTPException(404,"DB 또는 이전 저장소에 자산이 없습니다.")
        import anyio
        raw = await anyio.Path(resolve_asset_path(path)).read_bytes()
    else:
        try: raw = verify(raw,digest,size)
        except ValueError: raise HTTPException(500,"DB 자산 무결성 검증 실패") from None
    return bytes(raw),str(mime or "application/octet-stream"),str(name or "asset")
