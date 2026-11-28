"""Isolated transport fixture: no database, user account, or model is accessed."""
import asyncio
from pathlib import Path
from fastapi import FastAPI, Request
from fastapi.responses import Response, StreamingResponse
from interfaces.http.gateway import GatewayMiddleware
# Load the real helper without importing the full MCP/DB composition in this fixture.
import importlib.util
import sys
spec = importlib.util.spec_from_file_location('fixture_source_links', Path(sys.path[0])/'interfaces/mcp/source_links.py')
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)
source_links = module.source_links

marker = Path('fail-once')
if marker.exists():
    marker.unlink()
    raise RuntimeError('intentional test startup failure')

app = FastAPI()
app.add_middleware(GatewayMiddleware)

@app.get('/api/health')
def health():
    return {'status': 'ok'}

@app.get('/api/probe')
def probe(request: Request):
    return {'scheme': request.url.scheme, 'gateway': request.scope.get('knu.gateway', False),
            'image': source_links({'url': '/api/test-image'})['url']}

@app.get('/api/test-image')
def image():
    return Response(b'test-image-bytes', media_type='image/png')

@app.get('/api/events')
def events():
    async def stream():
        yield b'data: first\n\n'
        await asyncio.sleep(.4)
        yield b'data: second\n\n'
    return StreamingResponse(stream(), media_type='text/event-stream')
