"""OCR model controls and installation boundaries."""
import hashlib

import httpx
import pytest
from fastapi.testclient import TestClient
from api.main import app
from api import document_model, mineru_download
from parsers import mineru_runtime


def test_model_controls_are_admin_only(monkeypatch):
    monkeypatch.setenv('KNU_ADMIN_TOKEN','test-admin')
    with TestClient(app) as client:
        assert client.get('/api/admin/settings/document-model').status_code==401
        assert client.post('/api/admin/settings/document-model/unload').status_code==401
        assert client.post('/api/admin/settings/document-model/download').status_code==401


def test_removed_paddle_recognition_endpoint_is_not_exposed():
    with TestClient(app) as client:
        assert client.post('/api/document-vl/v1/chat/completions',json={}).status_code==404


def test_explicit_download_uses_the_installer(monkeypatch):
    monkeypatch.setenv('KNU_ADMIN_TOKEN', 'test-admin')
    started = []
    monkeypatch.setattr(mineru_download, 'start_download', lambda: started.append(True))
    client = TestClient(app, headers={'Authorization': 'Bearer test-admin'})
    assert client.post('/api/admin/settings/document-model/download').status_code == 200
    assert started == [True]


def test_missing_installed_artifact_is_observable_without_starting_a_download(monkeypatch):
    monkeypatch.setattr(mineru_runtime,'model_path',lambda:(_ for _ in ()).throw(RuntimeError('bundled model missing')))
    state=document_model.status()
    assert state['state']=='missing'
    assert not state['installed']
    assert 'bundled model missing' in state['error']


def test_missing_weights_never_report_ready(monkeypatch,tmp_path):
    monkeypatch.setenv('PDF_MINERU_MODEL_PATH',str(tmp_path))
    assert not document_model.installed()
    for name in ['config.json','model.safetensors','tokenizer.json']:(tmp_path/name).write_text('test')
    assert not document_model.installed()


def test_managed_download_verifies_files_and_removes_partial_weights_before_retry(monkeypatch, tmp_path):
    root = tmp_path / 'managed'
    monkeypatch.setenv('KNU_MANAGED_MINERU_ROOT', str(root))
    monkeypatch.delenv('PDF_MINERU_MODEL_PATH', raising=False)
    monkeypatch.setattr(mineru_runtime, 'bundled_model_path', lambda: tmp_path / 'old' / mineru_runtime.MODEL_REVISION)
    monkeypatch.setattr(mineru_runtime, 'supported', lambda: True)
    monkeypatch.setattr(mineru_download, '_PROGRESS', {'state': 'idle', 'downloaded_bytes': 0, 'error': None})
    files = {name: name.encode() for name in mineru_runtime.MODEL_FILES}
    manifest = {
        'schemaVersion': 1, 'model': mineru_runtime.MODEL_ID, 'revision': mineru_runtime.MODEL_REVISION,
        'bytes': sum(map(len, files.values())),
        'files': {name: {'bytes': len(data), 'sha256': hashlib.sha256(data).hexdigest()} for name, data in files.items()},
    }
    monkeypatch.setattr(mineru_download, '_MANIFEST', manifest)
    assert document_model.status()['download']['state'] == 'idle'
    with pytest.raises(RuntimeError, match='모델 설정'):
        mineru_runtime.model_path()

    corrupt = True

    def respond(request):
        assert not mineru_runtime.installed()
        data = files[request.url.path.rsplit('/', 1)[-1]]
        return httpx.Response(200, content=b'x' * len(data) if corrupt else data)

    client_type = httpx.Client
    transport = httpx.MockTransport(respond)
    monkeypatch.setattr(httpx, 'Client', lambda **options: client_type(transport=transport, **options))
    mineru_download._download(root)
    assert not mineru_runtime.installed()
    assert document_model.status()['download']['state'] == 'failed'
    assert not list(root.glob('.mineru-*'))

    corrupt = False
    mineru_download._download(root)
    installed = mineru_runtime.model_path()
    assert installed == root / mineru_runtime.MODEL_REVISION
    assert mineru_runtime.validate_bundle(installed, hashes=True) == manifest
    assert document_model.status()['download']['downloaded_bytes'] == manifest['bytes']
