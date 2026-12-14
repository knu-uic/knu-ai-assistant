import asyncio
import hashlib
from contextlib import asynccontextmanager
from types import SimpleNamespace
from unittest.mock import AsyncMock

import httpx
import pytest

from api import main, runtime_settings
from embedding import managed_model


@pytest.mark.parametrize("existing_content, saved_settings", [(False, False), (True, False), (False, True)])
@pytest.mark.parametrize("on_demand", [False, True])
def test_only_fresh_unsaved_installations_get_managed_defaults(
    monkeypatch, existing_content, saved_settings, on_demand,
):
    monkeypatch.setenv("KNU_MANAGED_EMBEDDING_DEFAULT", "1")
    monkeypatch.setenv("KNU_MANAGED_EMBEDDING_ON_DEMAND", "1" if on_demand else "0")
    monkeypatch.setenv("EMBEDDING_PROVIDER", "ollama")
    monkeypatch.setattr(managed_model, "supported", lambda: True)
    downloads = []
    monkeypatch.setattr(managed_model, "start_download", lambda: downloads.append(True))
    if saved_settings:
        runtime_settings.save_settings(runtime_settings.default_settings())
    execute = AsyncMock(
        return_value=SimpleNamespace(fetchone=AsyncMock(return_value=(existing_content,))),
    )

    @asynccontextmanager
    async def connection():
        yield SimpleNamespace(execute=execute)

    monkeypatch.setattr(main, "pool", SimpleNamespace(connection=connection))
    asyncio.run(main._prepare_managed_embedding())

    settings = runtime_settings.load_settings()["embedding"]
    if existing_content or saved_settings:
        assert settings["provider"] == "ollama"
        assert not downloads
    else:
        assert settings["provider"] == managed_model.PROVIDER
        assert settings["model"] == managed_model.MODEL
        assert settings["dimension"] == 1024
        assert settings["base_url"] == ""
        assert downloads == ([] if on_demand else [True])


def test_corrupt_managed_download_is_never_installed_and_can_be_retried(tmp_path, monkeypatch):
    monkeypatch.setenv("KNU_MANAGED_EMBEDDING_ROOT", str(tmp_path))
    expected = b"fixed-model"
    monkeypatch.setattr(
        managed_model, "FILES",
        {"model.safetensors": (len(expected), hashlib.sha256(expected).hexdigest())},
    )
    contents = b"bad-model!!"
    client_type = httpx.Client
    transport = httpx.MockTransport(lambda request: httpx.Response(200, content=contents))
    monkeypatch.setattr(httpx, "Client", lambda **options: client_type(transport=transport, **options))

    with pytest.raises(ValueError, match="무결성"):
        managed_model._install()
    assert managed_model.installed_model() is None

    contents = expected
    managed_model._install()
    installed = managed_model.installed_model()
    assert installed is not None
    assert (installed / "model.safetensors").read_bytes() == expected
