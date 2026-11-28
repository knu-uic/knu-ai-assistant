import asyncio
from contextlib import contextmanager
from copy import deepcopy
import json
import os
from pathlib import Path
from urllib.parse import urlsplit
from uuid import uuid4

import psycopg
import pytest

from api.review_contracts import ReviewRecord
from db.document_reviews import ReviewStore
from retrieval.document_review import ReviewWalker, ReviewRuntime, source_identity, verify_record, overview, parse_record


def doc(content_id=1, text='매출: 100'):
    from extractors.source_document import build_document
    return {'content_id':content_id,'title':f'자료 {content_id}','content':text,'blocks':build_document(text)['blocks']}


def test_quotes_and_calculations_are_distinct_and_verified():
    raw='전년 매출 100원, 올해 매출 112원'
    record=ReviewRecord.model_validate({'findings':[{'statement':'두 수치가 기재됨',
        'evidence':[{'quote':raw}]}],'calculations':[{'operation':'percent_change','operands':[
            {'quote':'전년 매출 100원','numeric_text':'100'},
            {'quote':'올해 매출 112원','numeric_text':'112'}]}]})
    findings,calculations,evidence=verify_record(record,raw,20,source_identity(doc(text=raw)),[])
    assert 'result' not in findings[0] and calculations[0]['result']=='12.00'
    assert calculations[0]['result_kind']=='server_computed'
    assert all(raw[e['char_start']-20:e['char_end']-20]==e['exact_quote'] for e in evidence)


@pytest.mark.parametrize('record',[
    {'findings':[{'statement':'환각','evidence':[{'quote':'없는 원문'}]}]},
    {'calculations':[{'operation':'sum','operands':[{'quote':'매출: 100','numeric_text':'10'},
                                                   {'quote':'매출: 100','numeric_text':'100'}]}]},
    {'findings':[{'statement':'다른 작업 근거','evidence':[{'quote':'매출: 100','evidence_id':str(uuid4())}]}]},
])
def test_invalid_quote_numeric_substring_or_unknown_ref_rejected(record):
    with pytest.raises(ValueError):
        verify_record(ReviewRecord.model_validate(record),'매출: 100',0,source_identity(doc()),[])


def test_no_internal_thought_or_model_computed_result_field():
    with pytest.raises(ValueError): ReviewRecord.model_validate({'thought':'keep this memory'})
    with pytest.raises(ValueError): ReviewRecord.model_validate({'calculations':[{
        'operation':'sum','operands':[{'quote':'1','numeric_text':'1'}]*2,'result':'99'}]})


def test_json_wrapper_only_is_accepted_not_prose_or_thought_dump():
    assert parse_record('```json\n{"unresolved":["미확인"]}\n```').unresolved==['미확인']
    with pytest.raises(ValueError):parse_record('설명: {"unresolved":[]}')
    with pytest.raises(ValueError):parse_record('<think>추론</think>{"unresolved":[]}')



def test_numeric_grouping_format_normalization_keeps_exact_source_number():
    raw='기준 1,000원; 비교 1,120원'
    record=ReviewRecord.model_validate({'calculations':[{'operation':'percent_change','operands':[
        {'quote':'기준 1,000원','numeric_text':'1000'},
        {'quote':'비교 1,120원','numeric_text':'1120'}]}]})
    _,calculations,_=verify_record(record,raw,0,source_identity(doc(text=raw)),[])
    assert calculations[0]['result']=='12.00'
    assert calculations[0]['operands'][0]['source_numeric_text']=='1,000'


def test_short_quote_cannot_turn_part_of_1000_into_10():
    raw='매출: 1000원'
    record=ReviewRecord.model_validate({'calculations':[{'operation':'sum','operands':[
        {'quote':'10','numeric_text':'10'},{'quote':'매출: 1000원','numeric_text':'1000'}]}]})
    with pytest.raises(ValueError):verify_record(record,raw,0,source_identity(doc(text=raw)),[])


@pytest.fixture
def store():
    url=os.getenv('KNU_REVIEW_TEST_DATABASE_URL')
    if not url: pytest.skip('dedicated review PostgreSQL required')
    if not urlsplit(url).path.startswith('/knu_review_test_'):
        pytest.fail('review tests require a disposable knu_review_test_ database')
    class Pool:
        @contextmanager
        def connection(self):
            with psycopg.connect(url) as conn: yield conn
    with psycopg.connect(url) as conn:
        conn.execute('TRUNCATE document_review_task CASCADE')
    return ReviewStore(Pool())


def create(store, docs, owner='portal:202200123'):
    return store.create(owner,'검토 목적: 전체 확인 및 전년 대비 매출 비교',[source_identity(d) for d in docs.values()])


def runtime(generator, source_chars=1000):
    async def generate(instructions,payload):
        return json.dumps(generator(json.loads(payload)),ensure_ascii=False)
    async def fits(instructions,payload):
        return len(json.loads(payload)['source_text'])<=source_chars
    return ReviewRuntime(generate,fits)


def test_resume_persists_coverage_and_reloads_comparison_evidence(store):
    docs={1:doc(1,'전년 매출: 100원'),2:doc(2,'올해 매출: 112원')}
    identity=create(store,docs); frames=[]
    def model(frame):
        frames.append(frame)
        text=frame['source_text']
        if frame['source']['content_id']==1:
            return {'findings':[{'statement':'전년 매출 확인','evidence':[{'quote':text}]}]}
        if not frame['lookup_evidence']: return {'lookup_query':'전년 매출'}
        previous=frame['lookup_evidence'][0]
        return {'findings':[{'statement':'전년·올해 매출 비교','evidence':[
            {'quote':previous['exact_quote'],'evidence_id':previous['evidence_id']},{'quote':text}]}],
            'calculations':[{'operation':'percent_change','operands':[
                {'quote':previous['exact_quote'],'evidence_id':previous['evidence_id'],'numeric_text':'100'},
                {'quote':text,'numeric_text':'112'}]}]}
    first=asyncio.run(ReviewWalker(store,docs.get,runtime(model)).step('portal:202200123',identity,1))
    assert first['status']=='partial' and not first['coverage_complete']
    # New objects simulate a worker restart. Only the DB ledger survives.
    restarted=ReviewStore(store.pool)
    last=asyncio.run(ReviewWalker(restarted,docs.get,runtime(model)).step('portal:202200123',identity,1))
    assert last['status']=='complete' and last['coverage_complete']
    assert last['reviewed_blocks']==last['total_blocks']==2 and len(frames)==3
    assert 'evidence_id' not in frames[1]['recent_records']
    rows,next_offset=store.sections('portal:202200123',identity)
    assert rows[1]['calculations'][0]['result']=='12.00' and next_offset is None
    assert len(rows[1]['findings'][0]['evidence_ids'])==2
    assert all('전년 매출: 100원' not in x['source_text'] for x in frames[1:])
    with pytest.raises(ValueError): store.get('portal:other',identity)
    with pytest.raises(ValueError): store.evidence('portal:other',identity)


def test_bad_quotes_never_commit_and_can_retry_after_failure(store):
    docs={1:doc()};identity=create(store,docs)
    walker=ReviewWalker(store,docs.get,runtime(lambda f:{'findings':[{
        'statement':'가짜','evidence':[{'quote':'가짜 원문'}]}]}))
    result=asyncio.run(walker.step('portal:202200123',identity))
    assert result['status']=='blocked' and result['reviewed_blocks']==0
    assert store.sections('portal:202200123',identity)[0]==[]
    good=ReviewWalker(store,docs.get,runtime(lambda f:{'unresolved':['확인할 항목 있음']}))
    assert asyncio.run(good.step('portal:202200123',identity))['coverage_complete']


def test_source_change_and_oversized_atomic_table_do_not_advance(store):
    docs={1:doc(text='<table><tr><td>'+'값 '*1000+'</td></tr></table>')};identity=create(store,docs)
    walker=ReviewWalker(store,docs.get,runtime(lambda f:{},source_chars=200))
    result=asyncio.run(walker.step('portal:202200123',identity))
    assert result['status']=='blocked' and result['reviewed_blocks']==0
    docs[1]=doc(text=docs[1]['content']+'변경')
    result=asyncio.run(walker.step('portal:202200123',identity))
    assert result['status']=='source_changed' and not result['coverage_complete']


def test_lease_and_transaction_rollback_preserve_cursor_and_no_partial_evidence(store):
    owner='portal:202200123';docs={1:doc()};identity=create(store,docs)
    lease=store.claim(owner,identity)
    with pytest.raises(ValueError): store.claim(owner,identity)
    source=source_identity(docs[1]);raw=docs[1]['content']
    _,_,evidence=verify_record(ReviewRecord.model_validate({'findings':[{
        'statement':'기재됨','evidence':[{'quote':raw}]}]}),raw,0,source,[])
    section={'block_start':1,'block_end':1,'char_start':0,'char_end':len(raw),
             'source_hash':source['source_hash'],'findings':[],'calculations':[],'unresolved':[]}
    # Duplicate evidence IDs cause a real SQL failure after section insertion.
    with pytest.raises(psycopg.errors.UniqueViolation):
        store.commit(owner,identity,lease,0,1,section,evidence+evidence)
    task=store.get(owner,identity)
    assert task['next_block']==1 and task['sections_done']==0
    assert store.sections(owner,identity)[0]==[] and store.evidence(owner,identity)[0]==[]
    with pytest.raises(ValueError): store.commit(owner,identity,lease,0,2,section,evidence)
    store.finish(owner,identity,lease)
    assert store.claim(owner,identity)!=lease


def test_many_sections_keep_worker_memory_bounded_and_exact_coverage(store):
    raw='\n\n'.join(f'원문구간-{i}: '+'기재내용 '*30 for i in range(24))
    docs={1:doc(text=raw)};identity=create(store,docs);frames=[]
    def generate(frame):
        frames.append(frame)
        return {'findings':[{'statement':'현재 구간 확인','evidence':[{'quote':frame['source_text'].strip()}]}]}
    walker=ReviewWalker(store,docs.get,runtime(generate,source_chars=220))
    for _ in range(10):
        result=asyncio.run(walker.step('portal:202200123',identity,4))
        if result['coverage_complete']: break
    assert result['coverage_complete'] and len(frames)>=20
    assert max(len(f['recent_records']) for f in frames)<=4000
    sections,_=store.sections('portal:202200123',identity,0,100)
    assert ''.join(raw[r['char_start']:r['char_end']] for r in sections)==raw
    assert [r['section_no'] for r in sections]==list(range(1,len(sections)+1))


def test_cancellation_releases_lease_without_marking_section_reviewed(store):
    docs={1:doc()};identity=create(store,docs)
    async def cancelled(*args): raise asyncio.CancelledError()
    async def fits(*args): return True
    with pytest.raises(asyncio.CancelledError):
        asyncio.run(ReviewWalker(store,docs.get,ReviewRuntime(cancelled,fits)).step('portal:202200123',identity))
    task=store.get('portal:202200123',identity)
    assert task['sections_done']==0 and task['lease_token'] is None and task['status']=='partial'






def test_separate_lookups_can_repin_both_comparison_sources(store):
    docs={1:doc(1,'수입: 100원'),2:doc(2,'지출: 40원'),3:doc(3,'두 항목의 합계를 검토한다.')}
    identity=create(store,docs)
    def generate(frame):
        if frame['source']['content_id']<3:
            return {'findings':[{'statement':'수치 확인','evidence':[{'quote':frame['source_text']}]}]}
        refs=frame.get('recent_evidence_refs',[])
        if not refs: return {'lookup_query':'수입'}
        if len(refs)==1: return {'lookup_query':'지출'}
        rows=frame['lookup_evidence']
        if len(rows)==1: return {'lookup_ids':[r['evidence_id'] for r in refs]}
        return {'calculations':[{'operation':'sum','operands':[
            {'evidence_id':rows[0]['evidence_id'],'quote':rows[0]['exact_quote'],'numeric_text':'100'},
            {'evidence_id':rows[1]['evidence_id'],'quote':rows[1]['exact_quote'],'numeric_text':'40'}]}]}
    result=asyncio.run(ReviewWalker(store,docs.get,runtime(generate)).step('portal:202200123',identity))
    assert result['coverage_complete']
    rows,_=store.records('portal:202200123',identity)
    assert rows[-1]['kind']=='calculation' and rows[-1]['record']['result']=='140'


def test_actual_hwp_snapshot_preserves_nested_tables_across_worker_sections(store):
    path=Path(__file__).resolve().parents[2]/'manager/.dev/merged-cell-hwp-20261015/stored-content.md'
    if not path.exists():pytest.skip('local HWP extraction fixture absent')
    raw=path.read_text();docs={1:doc(text=raw)};identity=create(store,docs);frames=[]
    def generate(frame):
        frames.append(frame)
        return {'findings':[{'statement':'현재 원문 구간 확인','evidence':[
            {'quote':frame['source_text'].strip()[:80]}]}]}
    result=asyncio.run(ReviewWalker(store,docs.get,runtime(generate,source_chars=5000)).step('portal:202200123',identity))
    assert result['coverage_complete'] and len(frames)>=2
    from retrieval.document_review import _review_source
    assert ''.join(f['source_text'] for f in frames)==_review_source(docs[1])[0]
    for frame in frames:
        assert frame['source_text'].count('<table>')==frame['source_text'].count('</table>')
    assert any('rowspan="9"' in frame['source_text'] for frame in frames)


def test_provisional_notes_with_lookup_are_never_committed(store):
    docs={1:doc()};identity=create(store,docs);calls=[]
    def generate(frame):
        calls.append(frame)
        if len(calls)==1:
            return {'lookup_query':'*','findings':[{'statement':'임시 추측',
                                                    'evidence':[{'quote':'원문에 없는 값'}]}]}
        return {'findings':[{'statement':'확인한 원문','evidence':[{'quote':'매출: 100'}]}]}
    result=asyncio.run(ReviewWalker(store,docs.get,runtime(generate)).step('portal:202200123',identity))
    assert result['coverage_complete'] and len(calls)==2
    rows,_=store.records('portal:202200123',identity)
    assert len(rows)==1 and rows[0]['record']['statement']=='확인한 원문'


def test_model_error_keeps_checkpoint_and_does_not_store_secret_exception_text(store):
    import httpx
    docs={1:doc()};identity=create(store,docs)
    async def generate(*args):raise httpx.ReadTimeout('SECRET_API_KEY_IN_EXCEPTION')
    async def fits(*args):return True
    result=asyncio.run(ReviewWalker(store,docs.get,ReviewRuntime(generate,fits)).step('portal:202200123',identity))
    assert result['status']=='error' and result['reviewed_blocks']==0
    assert 'ReadTimeout' in result['last_error'] and 'SECRET' not in result['last_error']
    assert store.get('portal:202200123',identity)['lease_token'] is None


def test_row_sections_resume_with_exact_quotes_and_merged_cell_context(store):
    from office_engine.blocks import build
    from common_tools.source_sections import review_projection
    owner='portal:202200123'
    document=build([{'kind':'table','table':{'rows':25,'cols':2,'cells':[
        {'row':0,'column':0,'colspan':2,'header':True,'text':'원본 표 제목'},
        {'row':1,'column':0,'rowspan':24,'text':'병합 분류'},
        *[{'row':r,'column':1,'text':f'행 {r+1}: '+'기록 '*30} for r in range(1,25)]]}}])
    docs={1:{**document,'content_id':1,'title':'일반 문서'}}
    identity=create(store,docs);frames=[]
    def model(frame):
        frames.append(frame)
        return {'findings':[{'statement':'제공된 원문 행 확인','evidence':[{'quote':frame['source_text']}]}]}
    for _ in range(30):
        # Fresh objects after every committed section exercise persistent cursors.
        walker=ReviewWalker(ReviewStore(store.pool),docs.get,runtime(model,source_chars=600))
        result=asyncio.run(walker.step(owner,identity,1))
        if result['status']!='partial':break
    assert result['coverage_complete'] and len(frames)>4
    text,ranges,_=review_projection(docs[1])
    assert ''.join(f['source_text'] for f in frames)==text
    assert any(c['continuing_merged_cells'] for f in frames for c in f['table_context'])
    sections,_=store.sections(owner,identity,0,100)
    assert ''.join(text[s['char_start']:s['char_end']] for s in sections)==text
    evidence,_=store.evidence(owner,identity,limit=100)
    assert all(text[e['char_start']:e['char_end']]==e['exact_quote'] for e in evidence)
    # Old block-based cursor versions cannot silently resume with row semantics.
    import hashlib
    assert source_identity(docs[1])['source_hash']!=hashlib.sha256(text.encode()).hexdigest()
