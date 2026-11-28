"""Compose the server document service independently of all tool transports."""
import re
from hashlib import sha256

import anyio

from common_tools.document_read import READ_RESULT_FITS
from common_tools.documents import DocumentService
from common_tools.references import annotate
from adapters.knu_documents import KnuDocumentProvider
from db.hybrid_search import read_table_rows


class KnuDocumentService(DocumentService):
    async def read(self, document_ref=None, *, source_ref=None, file_ref=None, scope=None, **args):
        if not source_ref or not source_ref.startswith('knu:table:'):
            return await super().read(document_ref, source_ref=source_ref, file_ref=file_ref, scope=scope, **args)
        match = re.fullmatch(r'knu:table:([1-9][0-9]{0,18})/([0-9a-f]{20}-[1-9][0-9]*(?:\.[1-9][0-9]*)*)', source_ref)
        if (not match or any(value is not None for value in
                (document_ref, file_ref, scope, args.get('page_start'), args.get('page_end'), args.get('end_block')))
                or args.get('start_block', 1) != 1):
            raise ValueError('표 참조는 원본 행 범위와 함께 사용하세요.')
        content_id, table_id = int(match[1]), match[2]
        start = args.get('start_row') or 1
        end = args.get('end_row')
        if end is not None and end < start:
            raise ValueError('끝 행은 시작 행 이상이어야 합니다.')
        revision = sha256(source_ref.encode()).hexdigest()
        if args.get('source_hash') not in (None, revision):
            return {'status': 'source_changed', 'source_ref': source_ref, 'content': None}
        budget = args.get('max_chars') or 6000
        probe = READ_RESULT_FITS.get()

        def read_rows(max_chars):
            return read_table_rows(content_id, table_id, start, end, max_chars=max_chars)

        def response(part):
            if part is None:
                return {'status': 'not_found', 'source_ref': source_ref, 'content': None}
            following = part.get('next_row_start')
            if following is not None and end is not None and following > end:
                following = None
            arguments = {'source_ref': source_ref, 'source_hash': revision, 'start_row': following}
            if end is not None:
                arguments['end_row'] = end
            if args.get('max_chars') is not None:
                arguments['max_chars'] = args['max_chars']
            return annotate({**part, 'source_ref': source_ref, 'source_hash': revision, 'next_row_start': following,
                'has_more': following is not None, 'next_arguments': arguments if following is not None else None,
                'status': part.get('status') or ('partial' if following is not None else 'complete')}, 'knu')

        part = await anyio.to_thread.run_sync(read_rows, budget)
        result = response(part)
        while part and result.get('content') and probe and not await probe(result):
            budget = min(budget - 1, len(result['content']) - 1)
            part = await anyio.to_thread.run_sync(read_rows, budget)
            result = response(part)
        return result


DOCUMENT_SERVICE = KnuDocumentService({'knu': KnuDocumentProvider()})
