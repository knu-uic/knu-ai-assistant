"""Notice-owned scratch directories; permanent bytes live in PostgreSQL."""
from contextvars import ContextVar
from functools import wraps
from pathlib import Path
import re
import shutil
import tempfile

_ROOT=ContextVar("notice_asset_working_root",default=None)


def working_root(fallback):
    return _ROOT.get() or Path(fallback)


def notice_workspace(function):
    @wraps(function)
    def collect(*args,**kwargs):
        from crawlers.methods.board_notice import ASSETS_DIR
        parent=Path(ASSETS_DIR).resolve()/"working-cache"
        parent.mkdir(parents=True,exist_ok=True)
        folder=Path(tempfile.mkdtemp(prefix="notice-",dir=parent))
        token=_ROOT.set(folder)
        try:
            item=function(*args,**kwargs)
            item["_working_dir"]=str(folder)
            return item
        except Exception as error:
            from db.document_jobs import DocumentPending
            if isinstance(error, DocumentPending):
                # Queue creation and download checkpoints already committed
                # the source bytes. This particular scratch copy is disposable.
                shutil.rmtree(folder, ignore_errors=True)
            raise
        finally:
            # The producer must not delete files before its consumer saves DB
            # blobs. Failures remain recoverable via checkpoints and scratch.
            _ROOT.reset(token)
    return collect


def dispose_working_cache(item):
    """Call only after the complete asset set and any review are committed."""
    from api.asset_files import ASSETS_ROOT, resolve_asset_path
    name=item.get("_working_dir")
    if name:
        folder=resolve_asset_path(name)
        expected=(ASSETS_ROOT/"working-cache").resolve()
        if folder.parent==expected and re.fullmatch(r"notice-[a-zA-Z0-9_-]+",folder.name) and not folder.is_symlink():
            shutil.rmtree(folder,ignore_errors=True)
    # Restored checkpoints are also disposable after final persistence. Only
    # exact, validated URL-hash directories created by restore_checkpoint_files.
    import hashlib
    url=item.get("url")
    if url:
        folder=ASSETS_ROOT/"checkpoint-cache"/hashlib.sha256(url.encode()).hexdigest()
        if folder.is_dir() and not folder.is_symlink():
            shutil.rmtree(folder,ignore_errors=True)
