"""Prepare the pinned OCR model on demand in the desktop application's data."""

import json
import logging
import os
import shutil
import tempfile
from pathlib import Path
from threading import Lock, Thread

from model_download import download_verified_files
from parsers import mineru_runtime as runtime
from process_lock import exclusive_file_lock

_MANIFEST = json.loads(Path(runtime.__file__).with_name("mineru_model_manifest.json").read_text(encoding="utf-8"))
_SOURCE = f"https://huggingface.co/{runtime.MODEL_ID}/resolve/{runtime.MODEL_REVISION}"
_LOCK = Lock()
_PROGRESS = {"state": "idle", "downloaded_bytes": 0, "error": None}
_LOGGER = logging.getLogger(__name__)


def _available() -> bool:
    return (runtime.managed_model_root() is not None and not os.getenv("PDF_MINERU_MODEL_PATH")
            and runtime.supported())


def status(*, installed: bool) -> dict:
    with _LOCK:
        progress = dict(_PROGRESS)
    if installed:
        progress.update(state="ready", downloaded_bytes=_MANIFEST["bytes"], error=None)
    elif progress["state"] == "ready":
        progress.update(state="idle", downloaded_bytes=0, error=None)
    return {"available": _available(), "total_bytes": _MANIFEST["bytes"], **progress}


def _report(size: int) -> None:
    with _LOCK:
        _PROGRESS["downloaded_bytes"] = size


def _install(root: Path) -> None:
    root.mkdir(parents=True, exist_ok=True)
    with exclusive_file_lock(root / ".install.lock"):
        if runtime.installed():
            return
        # A stopped server can leave staged bytes that no reader can use.
        for stale in root.glob(".mineru-*"):
            if stale.is_dir() and not stale.is_symlink():
                shutil.rmtree(stale)
        with tempfile.TemporaryDirectory(prefix=".mineru-", dir=root) as temporary:
            staged = Path(temporary) / "model"
            staged.mkdir()
            files = {name: (record["bytes"], record["sha256"]) for name, record in _MANIFEST["files"].items()}
            download_verified_files(_SOURCE, files, staged, _report)
            (staged / runtime.BUNDLE_MANIFEST).write_text(json.dumps(_MANIFEST), encoding="utf-8")
            runtime.validate_bundle(staged)
            destination = root / runtime.MODEL_REVISION
            if os.path.lexists(destination):
                destination.rename(Path(temporary) / "invalid")
            staged.rename(destination)


def _download(root: Path) -> None:
    try:
        _install(root)
    except Exception as error:
        _LOGGER.warning("MinerU Pro download failed (%s).", type(error).__name__)
        with _LOCK:
            _PROGRESS.update(state="failed", error="MinerU Pro 다운로드 또는 파일 검증에 실패했어요. 다시 시도해 주세요.")
    else:
        with _LOCK:
            _PROGRESS.update(state="ready", downloaded_bytes=_MANIFEST["bytes"], error=None)


def start_download() -> None:
    root = runtime.managed_model_root()
    if root is None or not _available():
        raise ValueError("현재 실행 환경에서는 앱이 MinerU Pro를 다운로드할 수 없어요.")
    with _LOCK:
        if _PROGRESS["state"] == "running" or runtime.installed():
            return
        _PROGRESS.update(state="running", downloaded_bytes=0, error=None)
        Thread(target=_download, args=(root,), name="knu-mineru-download", daemon=True).start()
