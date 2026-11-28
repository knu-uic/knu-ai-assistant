"""Document model controls remain authenticated; obsolete Paddle API is gone."""
from fastapi.testclient import TestClient
from api.main import app
from api import document_model
from parsers import mineru_runtime


def test_model_controls_are_admin_only(monkeypatch):
    monkeypatch.setenv('KNU_ADMIN_TOKEN','test-admin')
    with TestClient(app) as client:
        assert client.get('/api/admin/settings/document-model').status_code==401
        assert client.post('/api/admin/settings/document-model/unload').status_code==401


def test_removed_paddle_recognition_endpoint_is_not_exposed():
    with TestClient(app) as client:
        assert client.post('/api/document-vl/v1/chat/completions',json={}).status_code==404


def test_manual_model_download_endpoint_is_removed():
    with TestClient(app) as client:
        assert client.post('/api/admin/settings/document-model/prepare').status_code==404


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
