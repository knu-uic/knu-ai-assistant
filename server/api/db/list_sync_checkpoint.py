"""Successful list frontier, separate from URLs inserted by interrupted runs."""
from dataclasses import asdict,is_dataclass
import hashlib
import json
from db import documents


def signature(crawler):
    config=getattr(crawler,'config',None)
    value=asdict(config) if is_dataclass(config) else {'code':crawler.SOURCE_CODE,'base':crawler.BASE_URL}
    return hashlib.sha256(json.dumps(value,sort_keys=True,default=str).encode()).hexdigest()


def checkpoint(source_id,source_signature):
    with documents.sync_pool.connection() as conn:
        row=conn.execute('SELECT successful_at,signature FROM notice_list_sync_checkpoint WHERE source_id=%s',(source_id,)).fetchone()
    return row[0] if row and row[1] in {'',source_signature} else None


def known_before(source_id,records,successful_at):
    ordinary=[r['url'] for r in records if not r.get('is_pinned')]
    if not ordinary:return False
    with documents.sync_pool.connection() as conn:
        known=conn.execute('''SELECT url FROM crawl_url_state WHERE source_id=%s AND url=ANY(%s)
            AND first_discovered_at<=%s''',(source_id,ordinary,successful_at)).fetchall()
    return set(ordinary)<=set(r[0] for r in known)


def completed(source_id,source_signature,pages_total):
    with documents.sync_pool.connection() as conn:
        conn.execute('''INSERT INTO notice_list_sync_checkpoint(source_id,successful_at,signature,pages_total)
            VALUES(%s,clock_timestamp(),%s,%s) ON CONFLICT(source_id) DO UPDATE
            SET successful_at=EXCLUDED.successful_at,signature=EXCLUDED.signature,pages_total=EXCLUDED.pages_total''',
            (source_id,source_signature,pages_total))
