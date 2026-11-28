"""Resolve KNU data links for application and MCP requests."""
from __future__ import annotations
import os
from urllib.parse import urlsplit


def source_links(value):
    base=os.getenv('KNU_PUBLIC_BASE_URL','').strip().rstrip('/')
    if not base:
        from interfaces.http.gateway import REQUEST_ORIGIN
        base = REQUEST_ORIGIN.get()
    if not base:
        try:
            from fastmcp.server.dependencies import get_http_request
            request=get_http_request()
            url=urlsplit(str(request.url))
            base=f'{url.scheme}://{url.netloc}'
        except RuntimeError:
            base=os.getenv('KNU_API_BASE_URL','').strip().rstrip('/')
    if not base:
        return value
    def visit(item):
        if isinstance(item,list):return [visit(v) for v in item]
        if not isinstance(item,dict):return item
        return {key:(base+val if (key=='url' or key.endswith('_url')) and isinstance(val,str) and val.startswith('/api/') else visit(val)) for key,val in item.items()}
    return visit(value)
