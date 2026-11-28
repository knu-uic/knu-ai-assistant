"""Proxy identity and per-request asset origins; no DB or student login needed."""
from fastapi import Depends, FastAPI, Request
from fastapi.testclient import TestClient

from interfaces.http.gateway import GatewayMiddleware, REQUEST_ORIGIN
from interfaces.http.admin import require_admin
from api.document_source_links import source_links


def client(peer):
    app = FastAPI()
    app.add_middleware(GatewayMiddleware)

    @app.get('/api/probe')
    def probe(request: Request):
        return {'scheme': request.url.scheme, 'client': request.client.host,
                'gateway': request.scope.get('knu.gateway', False),
                'image': source_links({'url': '/api/notice-assets/5/content'})['url']}

    @app.get('/api/admin/probe', dependencies=[Depends(require_admin)])
    def admin():
        return {'ok': True}

    return TestClient(app, client=(peer, 1234))


def test_gateway_preserves_external_https_origin_and_blocks_local_privileges(monkeypatch):
    monkeypatch.delenv('KNU_PUBLIC_BASE_URL', raising=False)
    monkeypatch.setenv('KNU_ADMIN_TOKEN', 'local-test-token')
    headers = {'host': '100.88.1.2:8443', 'x-knu-gateway': '1',
               'x-forwarded-proto': 'https', 'x-forwarded-for': '100.88.1.3',
               'authorization': 'Bearer local-test-token'}
    with client('127.0.0.1') as c:
        result = c.get('/api/probe', headers=headers).json()
        assert result == {'scheme': 'https', 'client': '100.88.1.3', 'gateway': True,
                          'image': 'https://100.88.1.2:8443/api/notice-assets/5/content'}
        assert c.get('/api/admin/probe', headers=headers).status_code == 403
        # Even a claimed loopback client must never acquire local privileges.
        assert c.get('/api/admin/probe', headers={**headers, 'x-forwarded-for': '127.0.0.1'}).status_code == 403
        assert c.get('/api/admin/probe', headers={'authorization': 'Bearer local-test-token'}).status_code == 200
    assert REQUEST_ORIGIN.get() == ''


def test_external_forwarding_headers_are_not_trusted(monkeypatch):
    monkeypatch.delenv('KNU_PUBLIC_BASE_URL', raising=False)
    with client('203.0.113.2') as c:
        result = c.get('/api/probe', headers={'x-knu-gateway': '1', 'x-forwarded-proto': 'https',
                                              'x-forwarded-for': '127.0.0.1'}).json()
        assert result['scheme'] == 'http'
        assert result['client'] == '203.0.113.2'
        assert not result['gateway']


def test_missing_forwarded_client_does_not_become_local():
    with client('127.0.0.1') as c:
        result = c.get('/api/probe', headers={'x-knu-gateway': '1'}).json()
        assert result['client'] == 'gateway'
        assert c.get('/api/admin/probe', headers={'x-knu-gateway': '1'}).status_code == 403
