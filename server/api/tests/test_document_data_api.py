"""Shared MCP/chat document tools and authenticated data HTTP use one service."""
import asyncio,base64
import pytest
from fastapi.testclient import TestClient
from api.main import app
from api.deps import create_portal_access_token,revoke_access_token
from common_tools.documents import DocumentService
from test_common_tools import FileProvider
from test_mcp import _mcp_request,_tool_call_result

COMMON={'documents_read','spreadsheets_query','documents_get_pages','images_read','images_crop_page'}


@pytest.fixture
def sources(monkeypatch,tmp_path):
    from interfaces.http.shared import document_data
    provider=FileProvider(tmp_path)
    service=document_data.DOCUMENT_SERVICE
    monkeypatch.setattr(service,'providers',{'knu':provider})
    return provider,service


@pytest.mark.real_auth
@pytest.mark.parametrize('path,body',[
 ('read',{'document_ref':'knu:document:upload'}),
 ('pages',{'file_ref':'knu:file:source.pdf','page_start':1}),
 ('image',{'image_ref':'knu:image:source.png'}),
 ('crop',{'file_ref':'knu:file:source.pdf','page_number':1,'page_image_sha256':'0'*64,'bbox':[0,0,1,1]}),
 ('spreadsheet',{'file_ref':'knu:file:source.xlsx'}),
])
def test_document_data_requires_real_authentication_before_storage_access(sources,path,body):
    provider,_=sources
    with TestClient(app) as client:
        assert client.post('/api/document-data/'+path,json=body).status_code==401
        assert client.post('/api/document-data/'+path,json=body,headers={'Authorization':'Bearer internal-mcp-token'}).status_code==401
    assert not provider.calls


@pytest.mark.real_auth
def test_authenticated_read_page_crop_and_image_use_same_service(sources):
    provider,_=sources;token=create_portal_access_token('20260001');headers={'Authorization':'Bearer '+token}
    with TestClient(app) as client:
        read=client.post('/api/document-data/read',headers=headers,json={'document_ref':'knu:document:upload','file_ref':'knu:file:source.pdf','page_start':1})
        assert read.status_code==200 and 'Uploaded document' in read.json()['content']
        response=client.post('/api/document-data/pages',headers=headers,json={'file_ref':'knu:file:source.pdf','page_start':1})
        assert response.status_code==200;page=response.json();assert 'content' not in page
        assert page['images'][0]['mime_type']=='image/png'
        assert base64.b64decode(page['images'][0]['data_base64']).startswith(b'\x89PNG')
        digest=page['pages'][0]['image_sha256']
        args={'file_ref':'knu:file:source.pdf','page_number':1,'page_image_sha256':digest,'bbox':[0,0,.5,.5]}
        cropped=client.post('/api/document-data/crop',headers=headers,json=args)
        assert cropped.status_code==200
        image_ref=cropped.json()['related_images'][0]['image_ref']
        image=client.post('/api/document-data/image',headers=headers,json={'image_ref':image_ref})
        assert image.status_code==200 and image.json()['images']
        assert client.post('/api/document-data/crop',headers=headers,json={**args,'page_image_sha256':'0'*64}).status_code==422
        assert client.post('/api/document-data/pages',headers=headers,json={'file_ref':'knu:file:source.pdf','page_start':2}).status_code==422
        assert client.post('/api/document-data/pages',headers=headers,json={'file_ref':'unknown:file:source.pdf','page_start':1}).status_code==422
        assert revoke_access_token(token,'portal:20260001')
        assert client.post('/api/document-data/pages',headers=headers,json={'file_ref':'knu:file:source.pdf','page_start':1}).status_code==401


def test_data_api_rejects_executable_or_ambiguous_requests(sources):
    with TestClient(app) as client:
        for extra in [{'url':'https://example.test/a.pdf'},{'path':'/etc/passwd'},{'owner':'another-student'}]:
            assert client.post('/api/document-data/pages',json={'file_ref':'knu:file:source.pdf','page_start':1,**extra}).status_code==422
        assert client.post('/api/document-data/pages',json={'file_ref':'knu:file:source.pdf','page_start':1,'page_end':5}).status_code==422
        assert client.post('/api/document-data/crop',json={'file_ref':'knu:file:source.pdf','page_number':1,'page_image_sha256':'0'*64,'bbox':[-.1,0,1,1]}).status_code==422
        assert client.post('/api/document-data/spreadsheet',json={'file_ref':'knu:file:source.xlsx','action':'aggregate','function':'sum'}).status_code==422
        assert client.post('/api/document-data/spreadsheet',json={'file_ref':'knu:file:source.xlsx','sql':'DELETE'}).status_code==422


def test_spreadsheet_api_validates_and_passes_typed_query(sources,monkeypatch):
    _,service=sources;seen=[]
    def query(ref,args):
        seen.append((ref,args));return {'status':'ok','result':42}
    monkeypatch.setattr(service,'spreadsheet',query)
    with TestClient(app) as client:
        response=client.post('/api/document-data/spreadsheet',json={'file_ref':'knu:file:source.xlsx','action':'aggregate','sheet':'Data','header_start':1,'function':'sum','column':'B'})
    assert response.status_code==200 and response.json()['result']==42
    assert seen[0][0]=='knu:file:source.xlsx' and seen[0][1].column=='B'


def test_document_data_rate_limit_precedes_storage_access(sources,monkeypatch):
    from interfaces.http.shared import document_data
    provider,_=sources;monkeypatch.setattr(document_data,'allow_rate_limited_request',lambda *_:False)
    with TestClient(app) as client:
        assert client.post('/api/document-data/read',json={'document_ref':'knu:document:upload'}).status_code==429
    assert not provider.calls


def test_app_and_http_document_reads_share_original_data(sources):
    from api.document_tools import DOCUMENT_TOOLS
    from interfaces.http.client.chat import _tool_catalog

    read_args = {"file_ref": "knu:file:source.pdf", "page_start": 1}

    async def run():
        _, allowed = await _tool_catalog()
        assert all(allowed[name] is DOCUMENT_TOOLS[name] for name in COMMON)
        text = await allowed["documents_read"].run(read_args)
        pages = await allowed["documents_get_pages"].run(read_args)
        return text.structured_content, next(part.data for part in pages.content if part.type == "image")

    text, image = asyncio.run(run())
    with TestClient(app) as client:
        read = client.post("/api/document-data/read", json=read_args)
        pages = client.post("/api/document-data/pages", json=read_args)
    assert read.status_code == pages.status_code == 200
    assert "Uploaded document" in read.json()["content"] == text["content"]
    assert image == pages.json()["images"][0]["data_base64"]


def test_school_search_keeps_navigation_to_shared_document_tools(monkeypatch):
    from interfaces.mcp import server
    async def search(*_):
        return {'status':'ok','next_action':'documents_read','candidates':[{'content_id':1,
                'matched_chunks':[{'matched_chunk':'강의 자료','detail_arguments':{'document_ref':'knu:document:1','scope':'body'}}]}]}
    monkeypatch.setattr(server,'MCP_AUTH_TOKEN','boundary-test')
    monkeypatch.setattr(server,'_search_documents',search)
    with TestClient(app) as client:
        result=_tool_call_result(client,'boundary-test','knu_documents_search',{'query':'toast'})
    import json
    payload=json.loads(result['content'][0]['text'])
    assert 'next_action' not in payload
    hit=payload['candidates'][0]['matched_chunks'][0]
    assert hit['source_ref']=='knu:read:1/body' and 'detail_arguments' not in hit
    assert payload['candidates'][0]['document_ref']=='knu:document:1'
