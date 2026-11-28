import pytest
from fastapi.testclient import TestClient
from api.main import app
from api.deps import create_portal_access_token
from test_mcp import _mcp_request


@pytest.mark.real_auth
def test_remote_cannot_use_internal_mcp_token_but_student_can(monkeypatch):
    from interfaces.mcp import server
    monkeypatch.setattr(server,'MCP_AUTH_TOKEN','internal-network-test')
    request={'jsonrpc':'2.0','id':1,'method':'tools/list','params':{}}
    token=create_portal_access_token('20260001')
    with TestClient(app,client=('192.0.2.20',12345)) as client:
        assert _mcp_request(client,request,'internal-network-test').status_code==401
        response=_mcp_request(client,request,token);assert response.status_code==200
        assert len(response.json()['result']['tools']) == 7
    with TestClient(app,client=('127.0.0.1',12345)) as client:
        assert _mcp_request(client,request,'internal-network-test').status_code==200


@pytest.mark.real_auth
def test_manager_admin_is_local_even_with_valid_admin_token(monkeypatch):
    monkeypatch.setenv('KNU_ADMIN_TOKEN','admin-network-test')
    with TestClient(app,client=('192.0.2.20',12345)) as client:
        response=client.get('/api/admin/status',headers={'Authorization':'Bearer admin-network-test'})
        assert response.status_code==403


@pytest.mark.real_auth
def test_gateway_cannot_reuse_internal_token_even_when_origin_claims_loopback(monkeypatch):
    from interfaces.mcp import server
    monkeypatch.setattr(server, 'MCP_AUTH_TOKEN', 'internal-network-test')
    payload = {'jsonrpc': '2.0', 'id': 1, 'method': 'tools/list', 'params': {}}
    token = create_portal_access_token('20260001')
    headers = {'X-KNU-Gateway': '1', 'X-Forwarded-Proto': 'https',
               'X-Forwarded-For': '127.0.0.1'}
    with TestClient(app, client=('127.0.0.1', 12345), headers=headers) as client:
        assert _mcp_request(client, payload, 'internal-network-test').status_code == 401
        response = _mcp_request(client, payload, token)
        assert response.status_code == 200
        assert len(response.json()['result']['tools']) == 7
