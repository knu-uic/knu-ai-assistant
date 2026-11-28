"""TLS verification uses the generated CA; certificate validation stays enabled."""
import json
import ssl
import sys
import time
import urllib.error
import urllib.request

for _ in range(100):
    try:
        context = ssl.create_default_context(cafile=sys.argv[1])
        base = sys.argv[2]
        assert urllib.request.urlopen(base+'/api/health', context=context).status == 200
        break
    except (OSError, ValueError):
        time.sleep(.1)
else:
    raise RuntimeError('HTTPS validation failed')

probe = json.load(urllib.request.urlopen(base+'/api/probe', context=context))
assert probe == {'scheme': 'https', 'gateway': True, 'image': base+'/api/test-image'}
assert urllib.request.urlopen(probe['image'], context=context).read() == b'test-image-bytes'
try:
    urllib.request.urlopen(base+'/api/admin/probe', context=context)
except urllib.error.HTTPError as error:
    assert error.code == 403
else:
    raise RuntimeError('Admin route not blocked')
try:
    urllib.request.urlopen(base+'/api/health', context=ssl.create_default_context())
except urllib.error.URLError:
    pass
else:
    raise RuntimeError('Development certificate was trusted without installing its CA')
start = time.monotonic()
with urllib.request.urlopen(base+'/api/events', context=context) as response:
    assert response.readline() == b'data: first\n'
    first = time.monotonic()-start
    assert first < .35, f'Stream buffered: {first}'
    assert b'data: second' in response.read()
print('Verified HTTPS, certificate trust, proxy origin, image URL, image bytes, admin block and unbuffered SSE.')
