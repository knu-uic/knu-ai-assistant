"""Durable list-sync progress plus a session lock shared by API processes."""
from copy import deepcopy
from datetime import datetime,timezone
from threading import Lock,Thread
from uuid import uuid4
from psycopg.types.json import Jsonb
from db import documents
from pipelines.list_sync import select_sources,sync_notice_lists
from crawlers.registry import CRAWLERS

LOCK_ID=126350


def _now():return datetime.now(timezone.utc).isoformat()


def _write(conn,snapshot):
    snapshot['updated_at']=_now()
    conn.execute('''INSERT INTO notice_list_sync_state(singleton,snapshot) VALUES(true,%s)
        ON CONFLICT(singleton) DO UPDATE SET snapshot=EXCLUDED.snapshot,updated_at=now()''',(Jsonb(snapshot),))
    conn.commit()


def _read(conn):
    row=conn.execute('SELECT snapshot FROM notice_list_sync_state WHERE singleton=true').fetchone()
    return dict(row[0]) if row else {'status':'idle','sources':[]}


def _totals(state):
    sources=state['sources']
    state.update(sources_total=len(sources),sources_completed=sum(s['status'] in {'complete','failed'} for s in sources),
        sources_failed=sum(s['status']=='failed' for s in sources),
        pages_completed=sum(s.get('pages_completed',0) for s in sources),
        pages_skipped=sum(s.get('pages_skipped',0) for s in sources),
        pages_total=sum(s['pages_total'] or 0 for s in sources) if all(s.get('pages_total') is not None for s in sources) else None,
        notices=sum(s.get('notices',0) for s in sources),new=sum(s.get('new',0) for s in sources))


def status():
    with documents.sync_pool.connection() as conn:
        state=_read(conn)
        if state['status'] in {'queued','running'}:
            # A session advisory lock dies with its process/connection. A refresh
            # never guesses that the job ended from the age of its last page.
            available=conn.execute('SELECT pg_try_advisory_xact_lock(%s)',(LOCK_ID,)).fetchone()[0]
            if available:
                state=_read(conn)
                if state['status'] in {'queued','running'}:
                    state.update(status='interrupted',finished_at=_now(),error='서버가 중단되어 목록 동기화가 끝나지 않았습니다. 다시 동기화하세요.')
                    _write(conn,state)
    state['supported_sources']=[{'code':c.SOURCE_CODE,'name':c.SOURCE_NAME,'source_kind':c.KIND} for c in CRAWLERS]
    return state


def start(source_kind='notice',source_codes=None,force_full=False):
    selected=select_sources(source_kind,source_codes)
    holder=documents.sync_pool.connection();conn=holder.__enter__()
    acquired=False
    try:
        acquired=conn.execute('SELECT pg_try_advisory_lock(%s)',(LOCK_ID,)).fetchone()[0]
        if not acquired:
            return {**_read(conn),'already_running':True}
        state={'id':str(uuid4()),'status':'queued','force_full':force_full,'source_kind':source_kind,'started_at':_now(),
            'sources':[{'code':c.SOURCE_CODE,'name':c.SOURCE_NAME,'status':'pending','pages_total':None,
                        'pages_completed':0,'notices':0,'new':0} for c in selected]}
        _totals(state);_write(conn,state)
        initial=deepcopy(state)
        worker_holder=holder
        def run():
            mutex=Lock()
            def progress(event):
                with mutex:
                    for source in state['sources']:
                        if source['code']==event['code']:source.update(event);break
                    state['status']='running';_totals(state);_write(conn,state)
            try:
                sync_notice_lists(source_kind,[c.SOURCE_CODE for c in selected],progress=progress,force_full=force_full)
                with mutex:
                    _totals(state)
                    state.update(status='partial' if state['sources_failed'] else 'complete',finished_at=_now())
                    _write(conn,state)
            except Exception as error:
                state.update(status='failed',error=str(error),finished_at=_now());_write(conn,state)
            finally:
                try:
                    conn.rollback();conn.execute('SELECT pg_advisory_unlock(%s)',(LOCK_ID,));conn.commit()
                finally:worker_holder.__exit__(None,None,None)
        Thread(target=run,name='notice-list-sync',daemon=True).start()
        acquired=False # Ownership of the checked-out connection moved to the worker.
        holder=None
        return initial
    finally:
        if holder is not None:
            if acquired:
                conn.rollback();conn.execute('SELECT pg_advisory_unlock(%s)',(LOCK_ID,));conn.commit()
            holder.__exit__(None,None,None)
