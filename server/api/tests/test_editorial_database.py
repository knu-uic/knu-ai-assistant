"""Dedicated PostgreSQL: immediate visibility, original preservation, atomic publish and concurrency."""
import copy
import hashlib
import psycopg
import pytest
from fastapi import HTTPException
from psycopg.types.json import Jsonb
from test_database_assets import database
from api.editorial import DocumentEdit
from db import documents, editorial, curriculum
from office_engine.blocks import build,table_from_html
from bs4 import BeautifulSoup

def fixture_document(raw):
    soup=BeautifulSoup(raw,"html.parser")
    return build([{"kind":"table","table":table_from_html(str(node))} if node.name=="table" else {"kind":"text","text":node.get_text() if hasattr(node,"get_text") else str(node)} for node in soup.contents])
from office_engine.editor_blocks import to_editor
from office_engine.blocks import render

TABLE='<table><tr><th colspan="2">교육과정</th></tr><tr><td rowspan="2">◇ 교직</td><td>3</td></tr><tr><td>△ 기본이수</td></tr></table>'


def make_curriculum(database,monkeypatch):
    dsn,sid,cid,_=database
    monkeypatch.setattr(curriculum,'sync_pool',documents.sync_pool)
    extra={'retrieval_mode':'curriculum_sql','source_pdf_url':'https://test/first.pdf','source_sha256':'abc','page_count':1,
        'curriculum':{'admission_year_start':2021,'admission_year_end':2024,'admission_type':'freshman','page_number':1,'year_label':'2021~2024','range_basis':'원문','range_status':'resolved'}}
    extra['document']=fixture_document(TABLE)
    with psycopg.connect(dsn) as conn:
        conn.execute("UPDATE source SET department='컴퓨터공학과',kind='academic' WHERE source_id=%s",(sid,))
        conn.execute("UPDATE content SET content_type='academic',body_content=%s,content=%s,extra=%s WHERE content_id=%s",(TABLE,TABLE,Jsonb(extra),cid))
    return cid


def draft(cid,**changes):
    state=editorial.get_editorial(cid);d=copy.deepcopy(state['draft']);c=d.get('curriculum')
    return DocumentEdit(version=state['version'],source_token=state['source_token'],title=d['title'],summary=d['summary'],body_editor=to_editor(fixture_document(changes['body_html'])) if 'body_html' in changes else d['body_editor'],
        assets=[{'id':a['id'],'editor':a['editor']} for a in d['assets']],curriculum={k:c.get(k) for k in ('admission_year_start','admission_year_end','admission_type')} if c else None)


def test_curriculum_visible_immediately_and_drafts_do_not_hide_source(database,monkeypatch):
    cid=make_curriculum(database,monkeypatch)
    lookup=lambda:curriculum.get_curriculum_pages('컴퓨터공학과',2022)
    assert lookup()['status']=='ok' and len(lookup()['pages'])==1
    assert documents.get_stored_document(cid,content_type='academic') is not None
    saved=editorial.save_draft(cid,draft(cid,body_html=TABLE.replace('>3<','>4<')))
    assert saved['version']==1 and len(lookup()['pages'])==1
    editorial.publish(cid,1)
    page=lookup()['pages'][0]
    assert '>4<' in page['content'] and page['tables']
    assert page['admission_year_start']==2021 and page['admission_year_end']==2024
    assert documents.get_stored_document(cid,content_type='academic')
    editorial.save_draft(cid,draft(cid,body_html='<p>미승인 변경</p>'))
    assert '>4<' in lookup()['pages'][0]['content']
    assert len(lookup()['pages'])==1
    with psycopg.connect(database[0]) as conn:
        assert conn.execute('SELECT original FROM content_editorial WHERE content_id=%s',(cid,)).fetchone()[0]['original_content']==TABLE
        assert conn.execute('SELECT count(*) FROM content_editorial_revision WHERE content_id=%s',(cid,)).fetchone()[0]==3


def test_stale_editor_and_source_replacement(database,monkeypatch):
    cid=make_curriculum(database,monkeypatch)
    old=draft(cid);editorial.save_draft(cid,old)
    with pytest.raises(HTTPException) as err: editorial.save_draft(cid,old)
    assert err.value.status_code==409
    assert documents.is_editorial_protected('https://example.test/notice')
    assert documents.delete_documents_by_source(database[1])==0
    assert editorial.get_editorial(cid)['version']==1


def test_notice_atomic_reindex_and_blob_preservation(database,monkeypatch):
    from embedding import embed
    from api.runtime_settings import load_settings
    dsn,_,cid,_=database
    documents.insert_assets(cid,[{'kind':'attachment_docx','filename':'test.docx','source_url':'https://test/file','raw_bytes':b'original','extracted_text':'old attachment','extra':{'document':build([{'kind':'text','text':'old attachment'}],filename='test.docx')}}])
    dim=int(load_settings()['embedding']['dimension']);vector=[1.]+[0.]*(dim-1)
    documents.insert_chunks(cid,[(0,'old source',vector)])
    edit=draft(cid,body_html=TABLE);edit.assets[0].editor=to_editor(fixture_document('<p>corrected attachment</p>'))
    editorial.save_draft(cid,edit)
    calls=[]
    def embedding(title,body,attachments):
        calls.append((body,attachments));return [(0,body['text'] if isinstance(body,dict) else body,vector)]
    monkeypatch.setattr(embed,'embed_document_chunks',embedding)
    editorial.publish(cid,1)
    assert 'corrected attachment' in calls[0][1][0]['text']
    with psycopg.connect(dsn) as conn:
        assert conn.execute('SELECT content FROM content_chunk WHERE content_id=%s',(cid,)).fetchall()==[(fixture_document(TABLE)['text'],)]
        raw,digest=conn.execute('SELECT data,sha256 FROM content_asset_blob LIMIT 1').fetchone()
        assert bytes(raw)==b'original' and digest==hashlib.sha256(b'original').hexdigest()
        assert 'corrected attachment' in conn.execute('SELECT content FROM content WHERE content_id=%s',(cid,)).fetchone()[0]
    # A crawl that was already in flight cannot overwrite an administrator publication.
    documents.insert_assets(cid,[])
    documents.insert_chunks(cid,[(0,'stale crawl',vector)])
    with psycopg.connect(dsn) as conn:
        category=conn.execute('SELECT name FROM category WHERE category_id=(SELECT category_id FROM content WHERE content_id=%s)',(cid,)).fetchone()[0]
    documents.insert_document(database[1],'https://example.test/notice','stale title','stale content',category)
    with psycopg.connect(dsn) as conn:
        assert conn.execute('SELECT count(*) FROM content_asset_blob').fetchone()[0]==1
        assert conn.execute('SELECT content FROM content_chunk WHERE content_id=%s',(cid,)).fetchall()==[(fixture_document(TABLE)['text'],)]
        assert conn.execute('SELECT title FROM content WHERE content_id=%s',(cid,)).fetchone()[0]!='stale title'
    editorial.save_draft(cid,draft(cid,body_html='<p>never published</p>'))
    monkeypatch.setattr(embed,'embed_document_chunks',lambda *_:[(0,'bad',vector,'body',None,{'_search_segments':[{'error':'failed'}]})])
    with pytest.raises(HTTPException) as err: editorial.publish(cid,2)
    assert err.value.status_code==503
    with psycopg.connect(dsn) as conn:
        assert 'never published' not in conn.execute('SELECT content FROM content WHERE content_id=%s',(cid,)).fetchone()[0]


def test_approval_overlap_and_continuation_pages(database,monkeypatch):
    cid=make_curriculum(database,monkeypatch);editorial.save_draft(cid,draft(cid));editorial.publish(cid,1)
    with psycopg.connect(database[0]) as conn:
        other=conn.execute("INSERT INTO content(source_id,content_type,url,title,category_id,content,body_content,extra) SELECT source_id,content_type,'https://test/other',title,category_id,content,body_content,jsonb_set(extra,'{source_pdf_url}','\"https://test/second.pdf\"') FROM content WHERE content_id=%s RETURNING content_id",(cid,)).fetchone()[0]
    editorial.save_draft(other,draft(other))
    with pytest.raises(HTTPException) as err: editorial.publish(other,1)
    assert err.value.status_code==409
    with psycopg.connect(database[0]) as conn: conn.execute("UPDATE content SET extra=jsonb_set(extra,'{source_pdf_url}','\"https://test/first.pdf\"') WHERE content_id=%s",(other,))
    assert editorial.publish(other,1)['published_version']==1


def test_admin_http_auth_source_conflict_and_revision_flow(database,monkeypatch):
    from fastapi.testclient import TestClient
    from api.main import app
    monkeypatch.setenv('KNU_ADMIN_TOKEN','editorial-test-token')
    cid=make_curriculum(database,monkeypatch)
    headers={'Authorization':'Bearer editorial-test-token'}
    path=f'/api/admin/notices/{cid}/editorial'
    with TestClient(app) as client:
        assert client.get(path).status_code==401
        state=client.get(path,headers=headers)
        assert state.status_code==200 and 'approval_required' not in state.json()
        payload=draft(cid).model_dump()
        saved=client.put(path,headers=headers,json=payload)
        assert saved.status_code==200 and saved.json()['version']==1
        assert client.put(path,headers=headers,json=payload).status_code==409
        assert client.post(path+'/publish',headers=headers,json={'version':1}).status_code==200
        detail=client.get(f'/api/admin/notices/{cid}',headers=headers)
        assert detail.status_code==200 and detail.json()['editorial']['published_version']==1
        listing=client.get('/api/admin/notices',headers=headers).json()
        assert 'approval_required' not in listing['items'][0]
        assert client.post(path+'/revoke',headers=headers,json={'version':1}).status_code==404


def test_source_change_during_first_edit_is_rejected(database):
    cid=database[2];old=draft(cid)
    with psycopg.connect(database[0]) as conn:conn.execute("UPDATE content SET content='changed by crawler' WHERE content_id=%s",(cid,))
    with pytest.raises(HTTPException) as err:editorial.save_draft(cid,old)
    assert err.value.status_code==409


def test_actual_education_table_and_legend_roundtrip(database,monkeypatch):
    import json
    from pathlib import Path
    from bs4 import BeautifulSoup
    source=Path(__file__).resolve().parents[2]/'manager/.dev/education-curriculum-20261014/parsed.json'
    if not source.exists():pytest.skip('실제 교육학과 추출 시험 자료 없음')
    raw=json.loads(source.read_text())['years'][0]['markdown']
    cid=make_curriculum(database,monkeypatch)
    with psycopg.connect(database[0]) as conn:conn.execute("UPDATE content SET content=%s,body_content=%s,extra=jsonb_set(extra,'{document}',%s) WHERE content_id=%s",(raw,raw,Jsonb(fixture_document(raw)),cid))
    editorial.save_draft(cid,draft(cid));editorial.publish(cid,1)
    page=curriculum.get_curriculum_pages('컴퓨터공학과',2022)['pages'][0]
    before=BeautifulSoup(raw,'html.parser');after=BeautifulSoup(page['content'],'html.parser')
    def cells(soup):return [(c.get_text(' ',strip=True),c.get('rowspan'),c.get('colspan')) for c in soup.select('td,th')]
    assert cells(before)==cells(after)
    assert len(before.select('table'))==len(after.select('table'))==2
    for symbol in ('◇','△','☆','◆'):
        assert raw.count(symbol)==page['content'].count(symbol)
    with psycopg.connect(database[0]) as conn:
        tables=conn.execute("SELECT extra->'curriculum'->'table_representations' FROM content WHERE content_id=%s",(cid,)).fetchone()[0]
        assert all(t['source_kind']=='admin_verified' for t in tables)


def test_curriculum_pdf_is_readable_before_any_editorial_action(database,monkeypatch):
    import pymupdf
    from db.attachment_sources import load_attachment
    cid=make_curriculum(database,monkeypatch)
    with pymupdf.open() as pdf:
        pdf.new_page();pdf.new_page();raw=pdf.tobytes()
    digest=hashlib.sha256(raw).hexdigest()
    documents.insert_assets(cid,[{'kind':'attachment_pdf','filename':'curriculum.pdf','source_url':'https://test/first.pdf','raw_bytes':raw}])
    with psycopg.connect(database[0]) as conn:
        conn.execute("UPDATE content SET extra=jsonb_set(extra,'{source_sha256}',%s) WHERE content_id=%s",(Jsonb(digest),cid))
        aid=conn.execute('SELECT asset_id FROM content_asset WHERE content_id=%s',(cid,)).fetchone()[0]
        page2=conn.execute("INSERT INTO content(source_id,content_type,url,title,category_id,content,body_content,extra) SELECT source_id,content_type,'https://test/page2',title,category_id,content,body_content,jsonb_set(extra,'{curriculum,page_number}','2') FROM content WHERE content_id=%s RETURNING content_id",(cid,)).fetchone()[0]
    assert load_attachment(aid)['data']==raw
    editorial.save_draft(page2,draft(page2));editorial.publish(page2,1)
    assert load_attachment(aid)['data']==raw
    assert documents.get_stored_document(cid,content_type='academic') is not None



def test_notice_metadata_draft_publish_clear_and_legacy_preservation(database,monkeypatch):
    from embedding import embed
    from api.editorial import NoticeMetadataEdit
    from api.runtime_settings import load_settings
    dsn,_,cid,_=database
    dim=int(load_settings()['embedding']['dimension'])
    monkeypatch.setattr(embed,'embed_document_chunks',lambda *_:[(0,'body',[1.]+[0.]*(dim-1))])
    metadata={'posted_at':'2026-10-06',
        'audiences':[{'kind':'grade','value':'3학년','source_text':'3학년 대상'}],
        'periods':[{'kind':'application','starts_on':'2026-10-07','ends_on':'2026-10-23','source_text':'10/7~10/23','inferred_year':True}],
        'application':{'method':'온라인 신청','required_documents':['신청서'],'evidence':{'method':'온라인 신청'}}}
    edit=draft(cid);edit.notice_metadata=NoticeMetadataEdit(**metadata)
    original=editorial.get_editorial(cid)['draft']['notice_metadata']
    saved=editorial.save_draft(cid,edit)
    assert saved['draft']['notice_metadata']['audiences'][0]['value']=='3학년'
    with psycopg.connect(dsn) as conn:
        assert conn.execute('SELECT count(*) FROM notice_target WHERE notice_id=%s',(cid,)).fetchone()[0]==len(original['audiences'])
    editorial.publish(cid,1)
    with psycopg.connect(dsn) as conn:
        assert str(conn.execute('SELECT posted_at FROM content WHERE content_id=%s',(cid,)).fetchone()[0])=='2026-10-06'
        assert conn.execute('SELECT value,source_text FROM notice_target WHERE notice_id=%s',(cid,)).fetchone()==('3학년','3학년 대상')
        assert conn.execute('SELECT inferred_year FROM notice_period WHERE notice_id=%s',(cid,)).fetchone()[0]
        assert conn.execute('SELECT count(*) FROM notice_application WHERE notice_id=%s',(cid,)).fetchone()[0]==0
    from fastapi.testclient import TestClient
    from api.main import app
    monkeypatch.setenv('KNU_ADMIN_TOKEN','metadata-test-token')
    with TestClient(app) as client:
        detail=client.get(f'/api/admin/notices/{cid}',headers={'Authorization':'Bearer metadata-test-token'}).json()
        assert detail['audiences'][0]['value']=='3학년'
        assert detail['periods'][0]['inferred_year'] is True
        assert 'application' not in detail
    reopened=editorial.get_editorial(cid)
    assert reopened['draft']['notice_metadata']['periods'][0]['ends_on']=='2026-10-23'
    # Old editors omit the new field; a body-only edit must preserve metadata.
    editorial.save_draft(cid,draft(cid));editorial.publish(cid,2)
    assert editorial.get_editorial(cid)['draft']['notice_metadata']['audiences'][0]['value']=='3학년'
    edit=draft(cid);edit.notice_metadata=NoticeMetadataEdit()
    editorial.save_draft(cid,edit);editorial.publish(cid,3)
    with psycopg.connect(dsn) as conn:
        for table in ('notice_target','notice_period','notice_application'):
            assert conn.execute(f'SELECT count(*) FROM {table} WHERE notice_id=%s',(cid,)).fetchone()[0]==0
        assert conn.execute('SELECT original FROM content_editorial WHERE content_id=%s',(cid,)).fetchone()[0]['notice_metadata']==original



def test_canonical_audience_storage_and_editor_share_normalization(database,monkeypatch):
    from notice_metadata import empty_audience
    from api.editorial import NoticeMetadataEdit
    dsn,sid,_,_=database
    canonical={**empty_audience(),'grade_scope':'specified','grades':[4,3],
        'department_scope':'specified','department_codes':['computer'],
        'evidence':[{'field':'grades','source_text':'3~4학년 대상'}]}
    cid=documents.insert_document(sid,'https://test/normalized','3~4학년 모집','원문','수강',audience=canonical)
    with psycopg.connect(dsn) as conn:
        stored=conn.execute("SELECT extra->'notice_audience',extraction_version FROM content WHERE content_id=%s",(cid,)).fetchone()
        assert stored[0]['grades']==[3,4] and stored[1]==documents.CURRENT_NOTICE_EXTRACTION_VERSION
        assert conn.execute("SELECT value FROM notice_target WHERE notice_id=%s AND kind='grade' ORDER BY order_idx",(cid,)).fetchall()==[('3학년',),('4학년',)]
    for grade in (3,4):
        assert any(item['id']==cid for item in documents.list_content_for_scan(grades=[grade],departments=['컴퓨터공학과'])['items'])
    assert not any(item['id']==cid for item in documents.list_content_for_scan(grades=[2])['items'])
    state=editorial.get_editorial(cid)
    assert state['draft']['notice_metadata']['audience']['grades']==[3,4]
    edit=draft(cid)
    edit.notice_metadata=NoticeMetadataEdit(audience={**empty_audience(),'grade_scope':'all'})
    editorial.save_draft(cid,edit)
    from embedding import embed
    from api.runtime_settings import load_settings
    dim=int(load_settings()['embedding']['dimension'])
    monkeypatch.setattr(embed,'embed_document_chunks',lambda *_:[(0,'body',[1.]+[0.]*(dim-1))])
    editorial.publish(cid,1)
    with psycopg.connect(dsn) as conn:
        assert conn.execute("SELECT extra->'notice_audience'->>'grade_scope' FROM content WHERE content_id=%s",(cid,)).fetchone()[0]=='all'
        assert conn.execute("SELECT count(*) FROM notice_target WHERE notice_id=%s AND kind='grade'",(cid,)).fetchone()[0]==0
    assert editorial.get_editorial(cid)['draft']['notice_metadata']['audience']['grade_scope']=='all'



def test_old_free_text_categories_are_excluded_on_read_and_publish(database,monkeypatch):
    from notice_metadata import empty_audience
    from embedding import embed
    from api.runtime_settings import load_settings
    dsn,_,cid,_=database
    old={**empty_audience(),'grade_scope':'specified','grades':[3],
         'eligibility':['평점 3.0 이상'],'unresolved':[],
         'evidence':[{'field':'eligibility','source_text':'평점 3.0 이상'}]}
    with psycopg.connect(dsn) as conn:
        conn.execute("UPDATE content SET extra=%s WHERE content_id=%s",(Jsonb({'notice_audience':old}),cid))
        conn.execute("INSERT INTO notice_target(notice_id,kind,value,source_text) VALUES (%s,'eligibility','평점 3.0 이상','평점 3.0 이상')",(cid,))
    state=editorial.get_editorial(cid)
    assert state['draft']['notice_metadata']['audience']['grades']==[3]
    assert 'eligibility' not in state['draft']['notice_metadata']['audience']
    assert all(item['kind']!='eligibility' for item in documents.list_content_for_scan()['items'][0]['audiences'])
    editorial.save_draft(cid,draft(cid))
    dim=int(load_settings()['embedding']['dimension'])
    monkeypatch.setattr(embed,'embed_document_chunks',lambda *_:[(0,'body',[1.]+[0.]*(dim-1))])
    editorial.publish(cid,1)
    with psycopg.connect(dsn) as conn:
        extra=conn.execute('SELECT extra FROM content WHERE content_id=%s',(cid,)).fetchone()[0]
        assert 'eligibility' not in extra['notice_audience']
        assert conn.execute("SELECT count(*) FROM notice_target WHERE notice_id=%s AND kind='eligibility'",(cid,)).fetchone()[0]==0
        original=conn.execute('SELECT original FROM content_editorial WHERE content_id=%s',(cid,)).fetchone()[0]
        assert original['original_extra']['notice_audience']['eligibility']==['평점 3.0 이상']



def test_student_level_sql_rows_and_editor_roundtrip_keep_status_independent(database,monkeypatch):
    from notice_metadata import empty_audience
    from api.editorial import NoticeMetadataEdit
    from embedding import embed
    from api.runtime_settings import load_settings
    dsn,sid,_,_=database
    target={**empty_audience(),'student_level_scope':'specified','student_levels':['undergraduate','graduate'],
            'evidence':[{'field':'student_levels','source_text':'학부생 및 대학원생'}]}
    cid=documents.insert_document(sid,'https://test/student-level','청년대상 AI 기초교육','학부생 및 대학원생','행사(공모전)',audience=target)
    with psycopg.connect(dsn) as conn:
        rows=conn.execute('SELECT kind,value FROM notice_target WHERE notice_id=%s',(cid,)).fetchall()
        assert set(rows)=={('student_level','학부생'),('student_level','대학원생')}
    item=next(item for item in documents.list_content_for_scan()['items'] if item['id']==cid)
    assert {a['kind'] for a in item['audiences']}=={'student_level'}
    assert editorial.get_editorial(cid)['draft']['notice_metadata']['audience']['enrollment_statuses']==[]
    edit=draft(cid);edit.notice_metadata=NoticeMetadataEdit(audience={**target,'student_levels':['undergraduate'],
        'enrollment_scope':'specified','enrollment_statuses':['on_leave']})
    editorial.save_draft(cid,edit)
    dim=int(load_settings()['embedding']['dimension'])
    monkeypatch.setattr(embed,'embed_document_chunks',lambda *_:[(0,'body',[1.]+[0.]*(dim-1))])
    editorial.publish(cid,1)
    metadata=editorial.get_editorial(cid)['draft']['notice_metadata']['audience']
    assert metadata['student_levels']==['undergraduate'] and metadata['enrollment_statuses']==['on_leave']
    with psycopg.connect(dsn) as conn:
        assert set(conn.execute('SELECT kind,value FROM notice_target WHERE notice_id=%s',(cid,)).fetchall())=={('student_level','학부생'),('enrollment_status','휴학생')}
    with pytest.raises(psycopg.errors.CheckViolation):
        with psycopg.connect(dsn) as conn:
            conn.execute("INSERT INTO notice_target(notice_id,kind,value,source_text) VALUES (%s,'student_level','아무값','잘못된 값')",(cid,))


def test_new_metadata_stores_no_confidence_scores(database):
    from notice_metadata import empty_audience
    dsn,sid,_,_=database
    cid=documents.insert_document(sid,'https://test/no-score','교육 안내','본문','수강',
        audience={**empty_audience(),'student_level_scope':'specified','student_levels':['undergraduate','graduate'],
                  'evidence':[{'field':'student_levels','source_text':'학부생 및 대학원생'}]},
        periods=[{'kind':'application','starts_on':'2026-10-23','source_text':'10월 23일','confidence':1.0}])
    with psycopg.connect(dsn) as conn:
        assert conn.execute('SELECT confidence FROM notice_target WHERE notice_id=%s',(cid,)).fetchall()==[(None,),(None,)]
        assert conn.execute('SELECT confidence FROM notice_period WHERE notice_id=%s',(cid,)).fetchone()==(None,)
        extra=conn.execute('SELECT extra FROM content WHERE content_id=%s',(cid,)).fetchone()[0]
        assert 'confidence' not in str(extra['notice_audience'])
    assert 'confidence' not in str(documents.list_content_for_scan()['items'])


def test_retired_application_is_not_written_and_history_is_preserved(database,monkeypatch):
    import datetime
    from embedding import embed
    from api.runtime_settings import load_settings
    dsn,sid,cid,_=database
    with psycopg.connect(dsn) as conn:
        conn.execute('INSERT INTO notice_application(notice_id,method) VALUES (%s,%s)',(cid,'과거 추출 신청 정보'))
    new_id=documents.insert_document(sid,'https://test/without-application','장학 모집','신청 링크 https://forms.gle/example','장학',
        application={'method':'이전 호출 계약에서 넘어온 값'},
        periods=[{'kind':'application','starts_on':'2026-10-01','ends_on':'2026-10-30','source_text':'10월 접수'}])
    assert any(item['id']==new_id for item in documents.list_content_for_scan(status='open',as_of=datetime.date(2026,10,23))['items'])
    with psycopg.connect(dsn) as conn:
        assert conn.execute('SELECT count(*) FROM notice_application WHERE notice_id=%s',(new_id,)).fetchone()[0]==0
    assert 'application' not in editorial.get_editorial(cid)['draft']['notice_metadata']
    edit=draft(cid,body_html='<p>신청 링크 https://forms.gle/example</p>')
    editorial.save_draft(cid,edit)
    dim=int(load_settings()['embedding']['dimension'])
    monkeypatch.setattr(embed,'embed_document_chunks',lambda *_:[(0,'body',[1.]+[0.]*(dim-1))])
    editorial.publish(cid,1)
    with psycopg.connect(dsn) as conn:
        assert conn.execute('SELECT method FROM notice_application WHERE notice_id=%s',(cid,)).fetchone()[0]=='과거 추출 신청 정보'
    assert 'https://forms.gle/example' in documents.get_stored_document(cid)['content']


def test_department_board_effective_metadata_and_sql_audience_filters(database,monkeypatch):
    from notice_metadata import empty_audience
    from api.editorial import NoticeMetadataEdit
    dsn,sid,legacy_id,_=database
    with psycopg.connect(dsn) as conn:
        conn.execute("UPDATE source SET department='경영학과',name='경영학과 학과공지' WHERE source_id=%s",(sid,))
    # Previously collected posts must display the existing SQL source restriction without a new LLM call.
    state=editorial.get_editorial(legacy_id)
    assert state['draft']['notice_metadata']['audience']['department_codes']==['business']
    assert state['source_department']=='경영학과'
    edit=draft(legacy_id);edit.notice_metadata=NoticeMetadataEdit(audience=empty_audience())
    saved=editorial.save_draft(legacy_id,edit)
    assert saved['draft']['notice_metadata']['audience']['department_codes']==['business']
    targets=[empty_audience(),
        {**empty_audience(),'student_level_scope':'specified','student_levels':['undergraduate'],'enrollment_scope':'specified','enrollment_statuses':['enrolled']},
        {**empty_audience(),'student_level_scope':'specified','student_levels':['graduate'],'enrollment_scope':'specified','enrollment_statuses':['on_leave']},
        {**empty_audience(),'student_level_scope':'specified','student_levels':['undergraduate','graduate']}]
    ids=[documents.insert_document(sid,f'https://test/audience-{i}','상담신청 모집','원문','수강',audience=value) for i,value in enumerate(targets)]
    def scan(**filters):
        return {item['id'] for item in documents.list_content_for_scan(departments=['경영학과'],**filters)['items']} & set(ids)
    assert scan(student_levels=['undergraduate'],enrollment_statuses=['on_leave'])=={ids[0],ids[3]}
    assert scan(student_levels=['graduate'],enrollment_statuses=['on_leave'])=={ids[0],ids[2],ids[3]}
    assert scan(grades=[3])==set(ids)
    assert not documents.list_content_for_scan(departments=['컴퓨터공학과'])['items']
    from db.hybrid_search import search_keyword_documents
    from db import hybrid_search
    monkeypatch.setattr(hybrid_search,'sync_pool',documents.sync_pool)
    rows,_=search_keyword_documents(['상담신청'],content_type='notice',departments=['경영학과'],student_levels=['undergraduate'],enrollment_statuses=['on_leave'])
    assert {row['content_id'] for row in rows}=={ids[0],ids[3]}
    from api.runtime_settings import load_settings
    dim=int(load_settings()['embedding']['dimension']);vector=[1.]+[0.]*(dim-1)
    for cid in ids: documents.insert_chunks(cid,[(0,'상담신청',vector)])
    vector_rows=documents.search_chunks(vector,departments=['경영학과'],student_levels=['undergraduate'],enrollment_statuses=['on_leave'],content_ids=ids,limit=50)
    assert {row[22] for row in vector_rows}=={ids[0],ids[3]}
    monkeypatch.setenv('KNU_ADMIN_TOKEN','scope-test-token')
    from fastapi.testclient import TestClient
    from api.main import app
    with TestClient(app) as client:
        response=client.get(f'/api/admin/notices/{ids[3]}',headers={'Authorization':'Bearer scope-test-token'})
        assert response.status_code==200
        value=response.json()['audience']
        assert value['department_scope']=='specified' and value['department_codes']==['business']
        assert value['grade_scope']==value['enrollment_scope']=='all'



def test_curriculum_editor_contract_rejects_notice_metadata(database,monkeypatch):
    from api.editorial import NoticeMetadataEdit
    cid=make_curriculum(database,monkeypatch)
    state=editorial.get_editorial(cid)
    assert state['document_type']=='curriculum' and state['source_department']=='컴퓨터공학과'
    assert 'notice_metadata' not in state['draft'] and 'notice_metadata' not in state['original']
    edit=draft(cid);edit.notice_metadata=NoticeMetadataEdit()
    with pytest.raises(HTTPException) as error:editorial.save_draft(cid,edit)
    assert error.value.status_code==422
    edit=draft(cid);edit.summary='공지용 요약을 저장하면 안 됨'
    saved=editorial.save_draft(cid,edit)
    assert saved['draft']['summary']=='' and 'notice_metadata' not in saved['draft']
    editorial.publish(cid,1)
    with psycopg.connect(database[0]) as conn:
        row=conn.execute('SELECT summary,extra FROM content WHERE content_id=%s',(cid,)).fetchone()
        assert row[0] is None and 'notice_audience' not in row[1]
    assert curriculum.get_curriculum_pages('컴퓨터공학과',2022)['pages']


def test_curriculum_insert_discards_notice_fields_without_normalizing_them(database,monkeypatch):
    cid=make_curriculum(database,monkeypatch)
    with psycopg.connect(database[0]) as conn:
        category=conn.execute('SELECT c.name FROM category c JOIN content n USING(category_id) WHERE n.content_id=%s',(cid,)).fetchone()[0]
        extra=conn.execute('SELECT extra FROM content WHERE content_id=%s',(cid,)).fetchone()[0]
    documents.insert_document(database[1],'https://example.test/notice','교육과정',TABLE,category,
        summary='불필요한 고정 요약',audience={'invalid':'not even normalized'},periods=[{'invalid':'not a notice period'}],
        extra={**extra,'notice_audience':{'invalid':True}})
    with psycopg.connect(database[0]) as conn:
        summary,extra=conn.execute('SELECT summary,extra FROM content WHERE content_id=%s',(cid,)).fetchone()
        assert summary is None and 'notice_audience' not in extra
        assert conn.execute('SELECT count(*) FROM notice_target WHERE notice_id=%s',(cid,)).fetchone()[0]==0
        assert conn.execute('SELECT count(*) FROM notice_period WHERE notice_id=%s',(cid,)).fetchone()[0]==0
