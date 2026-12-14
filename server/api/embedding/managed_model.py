"""Install the fixed MLX embedding checkpoint inside the application's data root."""

import hashlib
import logging
import os
import platform
import tempfile
from functools import lru_cache
from importlib.util import find_spec
from pathlib import Path
from threading import Lock, Thread

from model_download import download_verified_files
from process_lock import exclusive_file_lock

PROVIDER = "mlx"
# Dataset keys include this identity. Change it when the vector space changes.
MODEL = "BAAI/bge-m3@mlx-fp16-v1"
DIMENSION = 1024
MAX_TOKENS = 8192
REVISION = "a37eddded9a6a1273a87fb8b0da0d1cdbd98aeec"
SOURCE = f"https://huggingface.co/mlx-community/bge-m3-mlx-fp16/resolve/{REVISION}"
FILES = {
    "config.json": (715, "2f0b6a5c00cf8653f67d93dd611b119f57e9199f876e137de63090dab4dfb426"),
    "tokenizer.json": (17098085, "5df1f55d60c9705a501ab9a75550728625740741fe4be308dac4806c16b7d51d"),
    "model.safetensors": (1135554209, "e8028acb2e77e0010d35ef75832d823edb5851c95682deef2bde86a45bd4441d"),
}
TOTAL_BYTES = sum(size for size, _ in FILES.values())
_LOGGER = logging.getLogger(__name__)
_LOCK = Lock()
_DOWNLOAD = {"state": "idle", "downloaded_bytes": 0, "error": None}


def supported() -> bool:
    return (platform.system() == "Darwin" and platform.machine().lower() in {"arm64", "aarch64"}
            and find_spec("mlx") is not None and find_spec("tokenizers") is not None)


def model_root() -> Path:
    configured = os.getenv("KNU_MANAGED_EMBEDDING_ROOT")
    if configured:
        return Path(configured).expanduser()
    from api.runtime_settings import settings_path
    return settings_path().parent / "models" / "embedding"


@lru_cache(maxsize=12)
def _sha256(path: Path, signature: tuple) -> str:
    # A file update invalidates the cached digest even when the size is unchanged.
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def _validated(directory: Path) -> bool:
    try:
        for name, (size, sha) in FILES.items():
            path = directory / name
            info = path.stat()
            signature = (info.st_dev, info.st_ino, info.st_size, info.st_mtime_ns, info.st_ctime_ns)
            if info.st_size != size or _sha256(path, signature) != sha:
                return False
    except OSError:
        return False
    return True


def installed_model() -> Path | None:
    directory = model_root() / REVISION
    return directory if _validated(directory) else None


def _update(**values) -> None:
    with _LOCK:
        _DOWNLOAD.update(values)


def status() -> dict:
    supported_here = supported()
    installed = supported_here and installed_model() is not None
    with _LOCK:
        progress = dict(_DOWNLOAD)
    if installed:
        progress.update(state="ready", downloaded_bytes=TOTAL_BYTES, error=None)
    return {
        "available": supported_here, "installed": installed,
        "model": MODEL, "dimension": DIMENSION, "total_bytes": TOTAL_BYTES, **progress,
    }


def _install() -> None:
    root = model_root()
    root.mkdir(parents=True, exist_ok=True)
    with exclusive_file_lock(root / ".install.lock"):
        if installed_model() is not None:
            return
        with tempfile.TemporaryDirectory(prefix=".bge-m3-", dir=root) as temporary:
            directory = Path(temporary) / "model"
            directory.mkdir()
            download_verified_files(SOURCE, FILES, directory, lambda size: _update(downloaded_bytes=size))
            target = root / REVISION
            if os.path.lexists(target):
                target.rename(Path(temporary) / "invalid")
            directory.rename(target)


def _download() -> None:
    try:
        _install()
    except Exception as exc:
        _LOGGER.warning("Managed embedding installation failed (%s).", type(exc).__name__)
        _update(state="failed", error="모델 다운로드 또는 파일 검증에 실패했습니다. 다시 시도하세요.")
    else:
        _update(state="ready", downloaded_bytes=TOTAL_BYTES, error=None)
        from retrieval.private_ai_core import prepare_model
        try:
            prepare_model("embedding")
        except Exception as exc:
            _LOGGER.warning("Managed embedding pack preparation failed (%s).", type(exc).__name__)


def start_download() -> dict:
    if not supported():
        raise ValueError("앱 관리 임베딩은 Apple Silicon의 MLX 환경에서 사용할 수 있습니다.")
    if installed_model() is None:
        with _LOCK:
            if _DOWNLOAD["state"] != "running":
                _DOWNLOAD.update(state="running", downloaded_bytes=0, error=None)
                Thread(target=_download, name="managed-embedding-download", daemon=True).start()
    return status()
