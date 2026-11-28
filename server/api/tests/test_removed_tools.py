import pytest
from fastapi.testclient import TestClient

from api.main import app
from test_mcp import _mcp_request


REMOVED = {
    'knu_search',
    'knu_list_notices', 'knu_get_curriculum',
    'knu_list_academic_documents', 'knu_search_notice_details', 'knu_search_notices',
    'knu_search_notice_chunks', 'knu_search_notice_keywords', 'knu_search_notice_keyword_chunks',
    'knu_search_academic_details', 'knu_get_notice_detail', 'knu_get_academic_detail',
    'knu_list_notice_attachments', 'knu_get_student_profile',
    'knu_get_portal_academic_data', 'knu_list_lms_courses',
}
APP_DOCUMENT_TOOLS = {
    'documents_read', 'spreadsheets_query', 'documents_get_pages', 'images_read', 'images_crop_page',
}


@pytest.mark.parametrize('name', sorted(REMOVED | APP_DOCUMENT_TOOLS))
def test_removed_tool_is_rejected_at_actual_mcp_endpoint(monkeypatch, name):
    from interfaces.mcp import server
    monkeypatch.setattr(server, 'MCP_AUTH_TOKEN', 'unit-mcp-token')
    assert not hasattr(server, name)
    with TestClient(app) as client:
        response = _mcp_request(client, {'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call',
            'params': {'name': name, 'arguments': {}}}, 'unit-mcp-token')
    assert response.status_code == 200
    result = response.json()
    assert result.get('error') or result.get('result', {}).get('isError'), result


def test_knu_client_and_public_catalog_have_no_compatibility_tools(monkeypatch):
    import asyncio
    from interfaces.http.client.chat import _tool_catalog
    from interfaces.mcp.server import mcp
    async def read():
        public = await mcp.get_tools()
        _, client_tools = await _tool_catalog()
        return set(public), set(client_tools)
    public, client_tools = asyncio.run(read())
    assert len(public) == 7 and len(client_tools) == 13
    assert not REMOVED & (public | client_tools)
    assert {'knu_documents_lookup', 'knu_documents_search'} <= public
    assert not {'knu_documents_list', 'knu_documents_curriculum'} & (public | client_tools)
    assert 'knu_documents' not in public
    assert APP_DOCUMENT_TOOLS <= client_tools
    assert not APP_DOCUMENT_TOOLS & public
    assert 'knu_submit_online_counseling' in public and 'knu_submit_online_counseling' not in client_tools
    history_tools = {'conversations_search', 'conversations_read'}
    assert history_tools <= client_tools
    assert not history_tools & public
