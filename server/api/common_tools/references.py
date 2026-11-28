"""Provider-qualified references; IDs from different stores never share a namespace."""
from __future__ import annotations
import re


def reference(provider, kind, key):
    return f'{provider}:{kind}:{key}'


def parse(value, kind):
    if not isinstance(value, str):
        raise ValueError('도구가 반환한 원본 참조를 사용하세요.')
    match = re.fullmatch(r'([a-z][a-z0-9_-]*):([a-z]+):(.+)', value)
    if not match or match[2] != kind:
        raise ValueError('참조 종류가 올바르지 않습니다.')
    return match[1], match[3]


def annotate(value, provider):
    """Add generic navigation references without changing source facts or URLs."""
    if isinstance(value,list):
        return [annotate(v,provider) for v in value]
    if not isinstance(value,dict):
        return value
    result={k:annotate(v,provider) for k,v in value.items()}
    for key,kind,target in [('content_id','document','document_ref'),('attachment_id','file','file_ref'),('asset_id','image','image_ref')]:
        if value.get(key) is not None:
            result[target]=reference(provider,kind,value[key])
    return result
