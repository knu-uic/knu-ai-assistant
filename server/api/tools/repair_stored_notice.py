"""Explicit, scoped repair of stored extraction, preserving original blobs.

Uses the normal extractors and embedding path. Does not change classification,
user drafts, source URLs, attachment IDs, or unrelated attachments.
"""
from __future__ import annotations
import hashlib
import json
import os
from pathlib import Path

from psycopg.types.json import Jsonb

from db.pool import sync_pool
from db.assets import payload, insert_blob
from db.attachment_sources import load_attachment
from db.documents import insert_chunks
from embedding.embed import embed_document_chunks
from embedding.rebuild import _stored_attachment_contents


def _reindex(conn, content_id, title, body):
    rows = conn.execute('''SELECT a.kind,a.filename,a.extracted_text,a.extra,a.asset_id,b.sha256,a.source_url
        FROM content_asset a LEFT JOIN content_asset_blob b USING(asset_id)
        WHERE a.content_id=%s AND COALESCE(a.extracted_text,'')<>'' ORDER BY a.order_idx,a.asset_id''', (content_id,)).fetchall()
    chunks = embed_document_chunks(title, body, _stored_attachment_contents(rows))
    errors = [s['error'] for c in chunks if len(c)>5 for s in c[5].get('_search_segments',[]) if s.get('error')]
    if errors:
        raise RuntimeError(f'Embedding failed for {len(errors)} search inputs; repair rolled back')
    insert_chunks(content_id, chunks, connection=conn)
    return len(chunks)


def _lock(conn, content_id):
    row = conn.execute('''SELECT title,body_content,content FROM content WHERE content_id=%s
        AND NOT EXISTS(SELECT 1 FROM content_editorial e WHERE e.content_id=content.content_id)
        FOR UPDATE''', (content_id,)).fetchone()
    if not row:
        raise ValueError('자료가 없거나 관리자 편집본이 있어 자동 수정하지 않습니다.')
    return row


def repair_body(content_id, rendered_body):
    """Caller renders downloaded original HTML and retains inline figure blocks."""
    with sync_pool.connection() as conn:
        title, body, content = _lock(conn, content_id)
        if body == rendered_body:
            return {'content_id':content_id,'changed':False}
        if not body or body not in content:
            raise ValueError('저장된 본문과 원문 조립 결과가 달라 자동 치환하지 않습니다.')
        updated = content.replace(body, rendered_body, 1)
        conn.execute('''UPDATE content SET body_content=%s,content=%s,content_sha256=%s,updated_at=now()
            WHERE content_id=%s''', (rendered_body, updated, hashlib.sha256(updated.encode()).hexdigest(),content_id))
        count = _reindex(conn, content_id, title, rendered_body)
    return {'content_id':content_id,'changed':True,'source_chunks':count}


def repair_attachment(asset_id, root):
    """Parse one original; wait via existing durable jobs for PDF pages."""
    from extractors.attachments import attachment_to_text
    from extractors.source_document import document_from_meta
    source = load_attachment(asset_id)
    root = Path(root);root.mkdir(parents=True,exist_ok=True)
    original = root / (str(asset_id)+Path(source['filename']).suffix)
    original.write_bytes(source['data'])
    # The repair runner uses page checkpoints for every PDF, including short
    # ones, so an interrupted repair never repeats completed VLM pages.
    old = os.environ.get('DOCUMENT_ASYNC_PAGE_THRESHOLD')
    os.environ['DOCUMENT_ASYNC_PAGE_THRESHOLD']='0'
    try:
        _, meta = attachment_to_text({'filename':source['filename'],'download_url':source['source_url']}, None,
            include_xlsx=True, defer_notice_url=source['notice_url'],
            resume_substeps=[{'key':'download','status':'complete','cache_path':str(original)}])
    finally:
        if old is None: os.environ.pop('DOCUMENT_ASYNC_PAGE_THRESHOLD',None)
        else: os.environ['DOCUMENT_ASYNC_PAGE_THRESHOLD']=old
    if meta.get('review_required') and (not meta.get('safe_partial') or not str(meta.get('extracted_text') or '').strip()):
        with sync_pool.connection() as conn:
            _lock(conn,source['notice_id'])
            conn.execute("UPDATE content_asset SET extra=jsonb_set(COALESCE(extra,'{}'::jsonb),'{reprocessing_attempt}',%s) WHERE asset_id=%s",
                (Jsonb({'status':'review_required','reason':meta.get('review_reason'),'analysis':meta.get('analysis')}),asset_id))
        return {'attachment_id':asset_id,'status':'review_required','reason':meta.get('review_reason'),'applied':False}
    derived = meta.get('derived_assets') or []
    checked = [(a,payload(a)) for a in derived]
    with sync_pool.connection() as conn:
        title, body, _ = _lock(conn, source['notice_id'])
        row = conn.execute('SELECT extra FROM content_asset WHERE asset_id=%s FOR UPDATE',(asset_id,)).fetchone()
        extra = dict(row[0] or {})
        extra.update(document=meta.get('document') or document_from_meta(meta),
                     extraction_review={'required':bool(meta.get('review_required')),'reason':meta.get('review_reason')})
        if meta.get('analysis'):extra['analysis']=meta['analysis']
        else:extra.pop('analysis',None)
        conn.execute('UPDATE content_asset SET extracted_text=%s,extra=%s WHERE asset_id=%s',
                     (meta['extracted_text'],Jsonb(extra),asset_id))
        # Only children of this attachment are replaced. The original row/blob
        # and all other attachment IDs remain stable.
        conn.execute("DELETE FROM content_asset WHERE content_id=%s AND extra->>'parentAttachment'=%s",
                     (source['notice_id'],source['filename']))
        order=conn.execute('SELECT COALESCE(max(order_idx),0)+1 FROM content_asset WHERE content_id=%s',(source['notice_id'],)).fetchone()[0]
        for n,(a,binary) in enumerate(checked):
            analysis=a.get('analysis') or {};figure=a.get('figure') or {}
            text=str(analysis.get('searchText') or a.get('extracted_text') or '').strip()
            if figure and text:text=f"{figure.get('marker') or '[그림]'}\n{figure.get('context') or ''}\n[그림 설명] {text}"
            child_extra={**(a.get('extra') or {}),'parentAttachment':source['filename'],'binaryId':a.get('binaryId'),
                         'figure':figure,'analysis':analysis,'width':a.get('width'),'height':a.get('height')}
            child_id=conn.execute('''INSERT INTO content_asset(content_id,kind,filename,source_url,mime_type,
                extracted_text,order_idx,extra) VALUES (%s,%s,%s,%s,%s,%s,%s,%s) RETURNING asset_id''',
                (source['notice_id'],a['kind'],a.get('filename'),source['source_url'],a.get('mime_type'),text,order+n,Jsonb(child_extra))).fetchone()[0]
            insert_blob(conn,child_id,binary)
        count=_reindex(conn,source['notice_id'],title,body)
        # Recompute review state from all attachments, rather than deleting a
        # notice-wide warning when only one attachment has been repaired.
        qualities=conn.execute("SELECT extracted_text FROM content_asset WHERE content_id=%s AND kind='attachment_hwp_structure'",(source['notice_id'],)).fetchall()
        quality=[json.loads(r[0]) for r in qualities if r[0]]
        reasons={r for q in quality for r in q.get('reviewReasons',[])}
        for (value,) in conn.execute('SELECT extra FROM content_asset WHERE content_id=%s',(source['notice_id'],)):
            a=(value or {}).get('analysis') or {};review=(value or {}).get('extraction_review') or {}
            if a.get('requiresReview') or a.get('status') in {'blocked','failed','partial'}:reasons.add('image_analysis_requires_review')
            if review.get('required'):reasons.add(review.get('reason') or 'attachment_review_required')
        if reasons:
            conn.execute('UPDATE extraction_review SET reason=%s,quality=%s,updated_at=now() WHERE url=%s',
                         (','.join(sorted(reasons)),Jsonb(quality),source['notice_url']))
        else:conn.execute('DELETE FROM extraction_review WHERE url=%s',(source['notice_url'],))
    return {'attachment_id':asset_id,'status':'review_required' if meta.get('review_required') else 'complete',
            'applied':True,'source_chunks':count,'quality':meta.get('quality'),'text_chars':len(meta['extracted_text'])}
