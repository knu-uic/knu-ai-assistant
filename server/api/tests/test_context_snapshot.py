"""Verify the shared runtime copy, including its bundled SDK and notices."""
import hashlib
import json
import os
from pathlib import Path

ENGINE = Path(__file__).resolve().parents[1] / "shared/agent_runtime"

def test_shared_runtime_matches_locked_source():
    manifest = json.loads((ENGINE / "manifest.json").read_text())
    assert manifest["format"] == 1
    assert {"worker.mjs", "lmstudio-tokenizer.mjs", "lmstudio-sdk.bundle.mjs",
            "lmstudio-sdk.NOTICES.txt", "lmstudio-sdk.manifest.json"} <= manifest["files"].keys()
    sdk = json.loads((ENGINE / "lmstudio-sdk.manifest.json").read_text())
    assert sdk["bundle_sha256"] == manifest["files"]["lmstudio-sdk.bundle.mjs"]
    assert sdk["notices_sha256"] == manifest["files"]["lmstudio-sdk.NOTICES.txt"]
    local = set(manifest.get("knuLocalFiles", ()))
    assert local <= manifest["files"].keys()
    for name, expected in manifest["files"].items():
        assert hashlib.sha256((ENGINE / name).read_bytes()).hexdigest() == expected, name
        source = os.environ.get("KNU_CODMES_AGENT_SOURCE")
        if source and name not in local:
            assert (Path(source) / name).read_bytes() == (ENGINE / name).read_bytes(), name
