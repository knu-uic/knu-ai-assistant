import hashlib
from pathlib import Path

from api import asset_files, asset_workspaces


def test_notice_cache_is_retained_until_consumer_disposes_it(tmp_path,monkeypatch):
    from crawlers.methods import board_notice
    monkeypatch.setattr(board_notice,"ASSETS_DIR",tmp_path)
    monkeypatch.setattr(asset_files,"ASSETS_ROOT",tmp_path)
    @asset_workspaces.notice_workspace
    def crawl():
        root=asset_workspaces.working_root(Path("fallback"))
        (root/"source.png").write_bytes(b"source")
        return {"url":"https://example.test/notice"}
    item=crawl()
    cache=Path(item["_working_dir"])
    assert cache.is_dir() and (cache/"source.png").is_file()
    assert asset_workspaces.working_root(Path("fallback"))==Path("fallback")
    restored=tmp_path/"checkpoint-cache"/hashlib.sha256(item["url"].encode()).hexdigest()
    restored.mkdir(parents=True)
    original=tmp_path/"original.png";original.write_bytes(b"preserve")
    asset_workspaces.dispose_working_cache(item)
    assert not cache.exists() and not restored.exists() and original.read_bytes()==b"preserve"


def test_cleanup_does_not_remove_unowned_directory(tmp_path,monkeypatch):
    monkeypatch.setattr(asset_files,"ASSETS_ROOT",tmp_path)
    original=tmp_path/"documents";original.mkdir()
    (original/"keep.png").write_bytes(b"keep")
    asset_workspaces.dispose_working_cache({"_working_dir":str(original)})
    assert (original/"keep.png").is_file()
