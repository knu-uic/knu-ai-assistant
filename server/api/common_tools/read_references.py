"""Compact references to verified locations in stored KNU documents."""
from __future__ import annotations

import re

from common_tools.references import parse, reference

_NUMBER = r'[1-9][0-9]{0,18}'
_BLOCK = r'[A-Za-z0-9][A-Za-z0-9:_-]{0,95}'
_LOCATION = re.compile(
    rf'(?P<document>{_NUMBER})/(?P<attachment>body|{_NUMBER})'
    rf'(?:/p(?P<page_start>{_NUMBER})-(?P<page_end>{_NUMBER}))?'
    rf'(?:/b(?P<block_id>{_BLOCK})(?:/r(?P<start_row>{_NUMBER})-(?P<end_row>{_NUMBER}))?)?'
)


def read_references(arguments: dict, source: dict) -> dict:
    """Return direct reads for the enclosing page and, when known, the matched table rows."""
    provider, document = parse(arguments['document_ref'], 'document')
    file_ref = arguments.get('file_ref')
    block = source.get('block_id')
    block = block if isinstance(block, str) and re.fullmatch(_BLOCK, block) else None
    if file_ref:
        file_provider, attachment = parse(file_ref, 'file')
        if file_provider != provider:
            return {}
    elif arguments.get('scope') == 'body':
        attachment = 'body'
    else:
        return {}
    location = f'{document}/{attachment}'
    page = arguments.get('page_start')
    if page is not None:
        location += f'/p{page}-{arguments.get("page_end") or page}'
    elif block:
        location += f'/b{block}'
    elif file_ref:
        return {}
    result = {'source_ref': reference(provider, 'read', location)}
    first = source.get('row_start', source.get('row'))
    last = source.get('row_end', first)
    if block and type(first) is int and type(last) is int and 1 <= first <= last:
        table = location if page is None else f'{location}/b{block}'
        result['table_ref'] = reference(provider, 'read', f'{table}/r{first}-{last}')
    return result


def read_arguments(value: str) -> dict:
    provider, key = parse(value, 'read')
    match = _LOCATION.fullmatch(key)
    if match is None:
        raise ValueError('검색 결과에 표시된 원문 참조를 사용하세요.')
    fields = match.groupdict()
    document = fields.pop('document')
    attachment = fields.pop('attachment')
    block = fields.pop('block_id')
    location = {name: int(number) for name, number in fields.items() if number is not None}
    first, last = location.get('page_start'), location.get('page_end')
    if (attachment == 'body' and first is not None
            or attachment != 'body' and first is None and block is None
            or first is not None and last < first
            or location.get('end_row', 0) < location.get('start_row', 0)):
        raise ValueError('원문 참조의 페이지 또는 표 범위가 올바르지 않습니다.')
    result = {'document_ref': reference(provider, 'document', document), **location}
    if attachment == 'body':
        result['scope'] = 'body'
    else:
        result['file_ref'] = reference(provider, 'file', attachment)
    if block is not None:
        result['block_id'] = block
    return result
