"""Derived answer crops never replace original attachments or search content."""
import hashlib,json
from psycopg.types.json import Jsonb
from db.pool import sync_pool
from db.assets import insert_blob


def save(source,page,pixels,metadata):
    identity=hashlib.sha256(json.dumps([source['attachment_id'],source['sha256'],page,metadata],sort_keys=True).encode()).hexdigest()
    with sync_pool.connection() as conn:
        conn.execute('SELECT pg_advisory_xact_lock(%s)',(int(identity[:15],16),))
        current=conn.execute('SELECT b.sha256 FROM published_attachment_asset a JOIN content_asset_blob b USING(asset_id) WHERE a.asset_id=%s AND a.content_id=%s',(source['attachment_id'],source['notice_id'])).fetchone()
        if not current or current[0]!=source['sha256']:
            raise ValueError('첨부 원본이 변경되었습니다. 페이지를 다시 조회하세요.')
        row=conn.execute("SELECT asset_id FROM content_asset WHERE content_id=%s AND extra->>'crop_identity'=%s",(source['notice_id'],identity)).fetchone()
        if row:aid=row[0]
        else:
            extra={'crop_identity':identity,'parent_attachment_id':source['attachment_id'],
                'source_sha256':source['sha256'],'page_number':page,'crop':metadata,
                'figure':{'label':'원본 페이지에서 잘라낸 이미지','pageNumber':page}}
            aid=conn.execute("""INSERT INTO content_asset(content_id,kind,filename,source_url,mime_type,extracted_text,order_idx,extra)
                VALUES (%s,'attachment_document_image',%s,%s,'image/png','',0,%s) RETURNING asset_id""",
                (source['notice_id'],f'page-{page}-crop-{identity[:12]}.png',source['source_url'],Jsonb(extra))).fetchone()[0]
            insert_blob(conn,aid,(pixels,hashlib.sha256(pixels).hexdigest()))
    return {'asset_id':aid,'reference':f'[그림:{aid}]','label':'원본 페이지에서 잘라낸 이미지',
        'parent_attachment':source['filename'],'page_number':page,
        'url':f'/api/notice-assets/{aid}/content',**metadata}
