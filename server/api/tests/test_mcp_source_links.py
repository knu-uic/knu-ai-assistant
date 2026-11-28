from api.document_source_links import source_links


def test_explicit_public_base_supports_proxy_prefix_without_mutating_sources(monkeypatch):
    monkeypatch.setenv('KNU_PUBLIC_BASE_URL','https://school.example/knu/')
    original={'related_images':[{'url':'/api/notice-assets/5/content','image_ref':'knu:image:5'}],
              'source_url':'https://original.example/image','text':'/api/notice-assets/5/content'}
    value=source_links(original)
    assert value['related_images'][0]['url']=='https://school.example/knu/api/notice-assets/5/content'
    assert original['related_images'][0]['url'].startswith('/api/')
    assert value['source_url']==original['source_url'] and value['text']==original['text']


def test_mcp_request_origin_is_used_for_external_image_links(monkeypatch):
    from fastmcp.server import dependencies
    from starlette.requests import Request
    monkeypatch.delenv('KNU_PUBLIC_BASE_URL',raising=False)
    request=Request({'type':'http','scheme':'http','server':('127.0.0.1',8001),'path':'/api/mcp','headers':[],'query_string':b''})
    monkeypatch.setattr(dependencies,'get_http_request',lambda:request)
    assert source_links({'url':'/api/notice-assets/5/content'})['url']=='http://127.0.0.1:8001/api/notice-assets/5/content'
