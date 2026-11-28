"""Owner-scoped review ledger. Commit evidence and cursor in one transaction."""
from uuid import uuid4
from psycopg.rows import dict_row
from psycopg.types.json import Jsonb


class ReviewStore:
    def __init__(self, pool=None):
        if pool is None:
            from db.pool import sync_pool
            pool = sync_pool
        self.pool = pool

    def create(self, principal, instruction, sources):
        identity = uuid4()
        with self.pool.connection() as conn:
            conn.execute('''INSERT INTO document_review_task(review_id,principal,instruction,sources)
                VALUES(%s,%s,%s,%s)''', (identity, principal, instruction, Jsonb(sources)))
        return str(identity)

    def get(self, principal, review_id):
        with self.pool.connection() as conn, conn.cursor(row_factory=dict_row) as cur:
            cur.execute('SELECT * FROM document_review_task WHERE review_id=%s AND principal=%s',
                        (review_id, principal))
            result = cur.fetchone()
        if result is None:
            raise ValueError('조회 가능한 검토 작업이 없습니다.')
        return result

    def claim(self, principal, review_id):
        token = uuid4()
        with self.pool.connection() as conn:
            row = conn.execute('''UPDATE document_review_task SET lease_token=%s,
                lease_until=now()+interval '5 minutes',status='running',updated_at=now(),last_error=NULL
                WHERE review_id=%s AND principal=%s AND status NOT IN ('complete','source_changed')
                  AND (lease_until IS NULL OR lease_until<now()) RETURNING review_id''',
                (token, review_id, principal)).fetchone()
        if row is None:
            raise ValueError('작업이 실행 중이거나 완료·원문 변경 상태입니다. status로 확인하세요.')
        return str(token)

    def finish(self, principal, review_id, token, status='partial', error=None):
        with self.pool.connection() as conn:
            conn.execute('''UPDATE document_review_task SET lease_token=NULL,lease_until=NULL,
                status=CASE WHEN status='complete' AND %s<>'source_changed' THEN status ELSE %s END,last_error=%s,updated_at=now()
                WHERE review_id=%s AND principal=%s AND lease_token=%s''',
                (status, status, error, review_id, principal, token))

    def commit(self, principal, review_id, token, source_index, next_block, section, evidence):
        with self.pool.connection() as conn, conn.cursor(row_factory=dict_row) as cur:
            cur.execute('''SELECT * FROM document_review_task WHERE review_id=%s AND principal=%s
                AND lease_token=%s AND lease_until>now() FOR UPDATE''', (review_id, principal, token))
            task = cur.fetchone()
            if task is None or (task['source_index'], task['next_block']) != (source_index, next_block):
                raise ValueError('검토 작업 잠금 또는 진행 위치가 변경되었습니다.')
            source = task['sources'][source_index]
            if (section['block_start'] != next_block or section['block_end'] > source['block_count']
                    or section['block_end'] < next_block
                    or section['source_hash'] != source['source_hash']):
                raise ValueError('순서를 건너뛴 검토 결과는 저장할 수 없습니다.')
            spans=source['_block_ranges']
            if (section['char_start'],section['char_end']) != (spans[next_block-1][0],spans[section['block_end']-1][1]):
                raise ValueError('기록의 문자 범위가 원문 블록 범위와 일치하지 않습니다.')
            seq = task['sections_done'] + 1
            cur.execute('''INSERT INTO document_review_section(review_id,section_no,content_id,source_hash,
                block_start,block_end,char_start,char_end,findings,unresolved,calculations)
                VALUES(%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s)''',
                (review_id, seq, source['content_id'], source['source_hash'], section['block_start'],
                 section['block_end'], section['char_start'], section['char_end'], Jsonb(section['findings']),
                 Jsonb(section['unresolved']), Jsonb(section['calculations'])))
            for item in evidence:
                cur.execute('''INSERT INTO document_review_evidence(evidence_id,review_id,section_no,
                    content_id,source_hash,char_start,char_end,exact_quote,source_numbers) VALUES(%s,%s,%s,%s,%s,%s,%s,%s,%s)''',
                    (item['evidence_id'], review_id, seq, item['content_id'], item['source_hash'],
                     item['char_start'], item['char_end'], item['exact_quote'],Jsonb(item['source_numbers'])))
            following = section['block_end'] + 1
            if following > source['block_count']:
                source_index += 1
                following = 1
            status = 'complete' if source_index == len(task['sources']) else 'running'
            cur.execute('''UPDATE document_review_task SET source_index=%s,next_block=%s,sections_done=%s,
                status=%s,lease_until=now()+interval '5 minutes',updated_at=now()
                WHERE review_id=%s''', (source_index, following, seq, status, review_id))
        # Returning proves the transaction context committed. Callers may only
        # release the current source input after this point.

    def evidence(self, principal, review_id, *, ids=None, query=None, offset=0, limit=8):
        self.get(principal, review_id)
        clauses, params = ['e.review_id=%s'], [review_id]
        if ids is not None:
            clauses.append('e.evidence_id=ANY(%s::uuid[])')
            params.append([str(x) for x in ids])
        if query:
            # Literal substring, not a wildcard supplied by the model.
            clauses.append("position(lower(%s) in lower(e.exact_quote))>0")
            params.append(query)
        with self.pool.connection() as conn, conn.cursor(row_factory=dict_row) as cur:
            cur.execute('''SELECT e.*,s.block_start,s.block_end FROM document_review_evidence e
                JOIN document_review_section s USING(review_id,section_no) WHERE '''+
                ' AND '.join(clauses)+' ORDER BY section_no,e.char_start,e.evidence_id LIMIT %s OFFSET %s',
                (*params, limit+1, offset))
            rows = cur.fetchall()
        more = len(rows)>limit
        return rows[:limit], offset+limit if more else None

    def sections(self, principal, review_id, offset=0, limit=8):
        self.get(principal, review_id)
        with self.pool.connection() as conn, conn.cursor(row_factory=dict_row) as cur:
            cur.execute('''SELECT * FROM document_review_section WHERE review_id=%s
                ORDER BY section_no LIMIT %s OFFSET %s''', (review_id, limit+1, offset))
            rows = cur.fetchall()
        return rows[:limit], offset+limit if len(rows)>limit else None

    def records(self, principal, review_id, offset=0, limit=8):
        """Page individual notes, not a potentially oversized section envelope."""
        self.get(principal, review_id)
        with self.pool.connection() as conn, conn.cursor(row_factory=dict_row) as cur:
            cur.execute('''SELECT s.section_no,s.content_id,s.source_hash,s.block_start,s.block_end,
                    s.char_start,s.char_end,r.kind,r.record
                FROM document_review_section s CROSS JOIN LATERAL (
                    SELECT 'finding'::text AS kind,x AS record,1 AS priority,ord
                    FROM jsonb_array_elements(s.findings) WITH ORDINALITY AS t(x,ord)
                    UNION ALL SELECT 'calculation',x,2,ord
                    FROM jsonb_array_elements(s.calculations) WITH ORDINALITY AS t(x,ord)
                    UNION ALL SELECT 'unresolved',x,3,ord
                    FROM jsonb_array_elements(s.unresolved) WITH ORDINALITY AS t(x,ord)
                ) r WHERE s.review_id=%s ORDER BY s.section_no,r.priority,r.ord
                LIMIT %s OFFSET %s''', (review_id, limit+1, offset))
            rows=cur.fetchall()
        return rows[:limit], offset+limit if len(rows)>limit else None
