"""Server-owned page assets, independent of inference settings."""
import os
from pathlib import Path


def root(assets_root,digest):
    from api.asset_workspaces import working_root
    folder=Path(assets_root or working_root(os.getenv('DOCUMENT_ASSETS_ROOT','data/assets'))).resolve()/'documents'/digest/'pages'
    folder.mkdir(parents=True,exist_ok=True)
    return folder
