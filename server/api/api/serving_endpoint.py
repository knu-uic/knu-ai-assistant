"""Administrator-configured remote serving endpoints (never supplied by students)."""
from urllib.parse import urlsplit, urlunsplit
from fastapi import HTTPException


def vllm_base_url(value):
    parsed = urlsplit(value or 'http://127.0.0.1:8000/v1')
    if (parsed.scheme not in {'http', 'https'} or not parsed.hostname
            or parsed.username or parsed.password or parsed.query or parsed.fragment):
        raise HTTPException(422, 'vLLM 서버의 HTTP(S) 주소를 확인해주세요.')
    try:
        parsed.port
    except ValueError:
        raise HTTPException(422, 'vLLM 서버 포트가 올바르지 않습니다.') from None
    # Keep reverse-proxy path prefixes. Students cannot override this URL.
    path = parsed.path.rstrip('/')
    if not path.endswith('/v1'):
        path += '/v1'
    return urlunsplit((parsed.scheme, parsed.netloc, path, '', ''))
