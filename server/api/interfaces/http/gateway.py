"""Accept forwarding metadata only from the loopback Caddy sidecar.

Uvicorn runs with --no-proxy-headers. Caddy overwrites the marker and forwarded
headers; remote users cannot turn a proxied request into local administration.
"""
from ipaddress import ip_address
from contextvars import ContextVar

REQUEST_ORIGIN = ContextVar("knu_request_origin", default="")


class GatewayMiddleware:
    def __init__(self, app):
        self.app = app

    async def __call__(self, scope, receive, send):
        if scope['type'] in {'http', 'websocket'}:
            headers = dict(scope.get('headers', []))
            peer = (scope.get('client') or ('', 0))[0]
            if peer in {'127.0.0.1', '::1'} and headers.get(b'x-knu-gateway') == b'1':
                scope = dict(scope)
                scope['knu.gateway'] = True
                # Never keep loopback identity after traversing the external gateway.
                client = 'gateway'
                try:
                    client = str(ip_address(headers.get(b'x-forwarded-for', b'').decode('ascii')))
                except (ValueError, UnicodeDecodeError):
                    pass
                scope['client'] = (client, 0)
                if headers.get(b'x-forwarded-proto') == b'https':
                    scope['scheme'] = 'wss' if scope['type'] == 'websocket' else 'https'
        token = None
        if scope['type'] == 'http':
            host = dict(scope.get('headers', [])).get(b'host', b'').decode('latin1')
            if host:
                token = REQUEST_ORIGIN.set(f"{scope.get('scheme', 'http')}://{host}")
        try:
            await self.app(scope, receive, send)
        finally:
            if token is not None:
                REQUEST_ORIGIN.reset(token)
