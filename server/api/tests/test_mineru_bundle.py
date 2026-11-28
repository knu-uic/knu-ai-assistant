"""Model packaging can be checked without loading Torch or downloading weights."""
import importlib.util
import json
import sys
from pathlib import Path
from types import SimpleNamespace
import pytest

spec=importlib.util.spec_from_file_location('model_under_test',Path(__file__).parents[1]/'parsers/mineru_runtime.py')
runtime=importlib.util.module_from_spec(spec);spec.loader.exec_module(runtime)


def source_model(root):
    source=root/runtime.MODEL_REVISION;source.mkdir(parents=True)
    for name in runtime.MODEL_FILES:(source/name).write_text('source: '+name,encoding='utf-8')
    (source/'preprocessor_config.json').write_text('{}')
    (source/'README.md').write_text('upstream attribution')
    return source


def test_bundle_materializes_hub_symlinks_and_verifies_before_publication(monkeypatch,tmp_path):
    source=source_model(tmp_path/'source')
    external=tmp_path/'blob';external.write_bytes((source/'model.safetensors').read_bytes())
    (source/'model.safetensors').unlink();(source/'model.safetensors').symlink_to(external)
    monkeypatch.setattr(runtime,'prepare_cache',lambda:source)
    result=runtime.prepare_bundle(tmp_path/'application/models/mineru')
    packaged=Path(result['path'])
    assert not (packaged/'model.safetensors').is_symlink()
    assert runtime.validate_bundle(packaged,hashes=True)['revision']==runtime.MODEL_REVISION
    assert (packaged/'README.md').read_text()=='upstream attribution'
    monkeypatch.setattr(runtime,'prepare_cache',lambda:pytest.fail('ready bundle must not download again'))
    assert runtime.prepare_bundle(tmp_path/'application/models/mineru')['path']==result['path']


def test_packaged_weights_win_over_hub_caches_and_work_without_a_hub_client(monkeypatch,tmp_path):
    source=source_model(tmp_path/'source');monkeypatch.setattr(runtime,'prepare_cache',lambda:source)
    result=runtime.prepare_bundle(tmp_path/'application/models/mineru');packaged=Path(result['path'])
    monkeypatch.delenv('PDF_MINERU_MODEL_PATH',raising=False)
    monkeypatch.setattr(runtime,'bundled_model_path',lambda:packaged)
    monkeypatch.setitem(sys.modules,'huggingface_hub',SimpleNamespace(snapshot_download=lambda *_a,**_k:pytest.fail('network/cache fallback not allowed')))
    assert runtime.model_path()==packaged
    assert runtime.installed()
    (packaged/'model.safetensors').write_bytes(b'corrupt')
    assert not runtime.installed()
    with pytest.raises(RuntimeError,match='손상'):runtime.model_path()


def test_failed_preparation_does_not_publish_partial_models(monkeypatch,tmp_path):
    source=source_model(tmp_path/'source');(source/'tokenizer.json').unlink()
    monkeypatch.setattr(runtime,'prepare_cache',lambda:source)
    root=tmp_path/'application/models/mineru'
    with pytest.raises(RuntimeError):runtime.prepare_bundle(root)
    assert not (root/runtime.MODEL_REVISION).exists()
    assert not list(root.glob('.mineru-stage-*'))


def test_manifest_detects_changed_bytes_even_when_file_length_matches(monkeypatch,tmp_path):
    source=source_model(tmp_path/'source');monkeypatch.setattr(runtime,'prepare_cache',lambda:source)
    packaged=Path(runtime.prepare_bundle(tmp_path/'models')['path'])
    file=packaged/'model.safetensors';file.write_bytes(b'x'*file.stat().st_size)
    with pytest.raises(RuntimeError,match='checksum'):runtime.validate_bundle(packaged,hashes=True)
