"""Admission/profile/curriculum lookup against a dedicated PostgreSQL database."""
from uuid import uuid4

import psycopg
import pytest
from fastapi.testclient import TestClient

from api.deps import create_portal_access_token
from api.main import app
from db import documents, lms, users, curriculum
from psycopg.types.json import Jsonb
from test_database_assets import database
from test_hybrid_search_database import hybrid_database, make
from test_mcp import _curriculum_lookup_args
from test_mcp import _tool_call


@pytest.mark.real_auth
def test_profile_and_curriculum_search_use_intake_instead_of_current_grade(hybrid_database, monkeypatch):
    from interfaces.mcp import server
    monkeypatch.setattr(server, 'MCP_AUTH_TOKEN', None)
    monkeypatch.setattr(users, 'sync_pool', documents.sync_pool)
    monkeypatch.setattr(curriculum, 'sync_pool', documents.sync_pool)
    monkeypatch.setattr(lms, 'sync_pool', documents.sync_pool)
    dsn, sid, _, _ = hybrid_database
    student = '2022' + str(uuid4().int % 10000000000).zfill(10)
    original = '2022~2024년 입학생에게 적용됩니다.\n| 학년/학기 | 과목 |\n| --- | --- |\n| 1-1 | 프로그래밍 |\n| 4-2 | 졸업프로젝트 |'
    try:
        with psycopg.connect(dsn) as conn:
            conn.execute("INSERT INTO users(student_id,name,major,year) VALUES (%s,'교과과정 시험','컴퓨터공학과',1)", (student,))
            own = make(conn, sid, '컴퓨터공학과 2022~2024년 입학생 교과과정', original, kind='academic', vec='[1,0]')
            newer = make(conn, sid, '컴퓨터공학과 2025년 입학생 교과과정', '2025년 입학생에게 적용됩니다.', kind='academic', vec='[0,1]')
            other = make(conn, sid, '경영학과 2024년 입학생 교과과정', '2024년 입학생 2학년 경영학원론', kind='academic', vec='[1,0]')
            conn.execute("UPDATE source SET department='컴퓨터공학과' WHERE source_id IN (SELECT source_id FROM content WHERE content_id=ANY(%s))", ([own, newer],))
            conn.execute("UPDATE source SET department='경영학과' WHERE source_id=(SELECT source_id FROM content WHERE content_id=%s)", (other,))
            for cid, start, end, page in [(own,2022,2024,1),(newer,2025,2025,2),(other,2024,2024,1)]:
                conn.execute('UPDATE content SET extra=%s WHERE content_id=%s', (Jsonb({
                    'retrieval_mode':'curriculum_sql', 'page_count':2,
                    'source_pdf_url':'https://example.test/curriculum.pdf', 'source_sha256':'0'*64,
                    'curriculum':{'page_number':page,'admission_year_start':start,'admission_year_end':end,
                                  'year_label':f'{start}~{end}학년도 입학자 적용','range_basis':'explicit_range'}}), cid))
        from editorial_fixtures import approve_curriculum_fixtures
        with psycopg.connect(dsn) as approval_conn:
            approve_curriculum_fixtures(approval_conn)
        token = create_portal_access_token(student)
        with TestClient(app) as client:
            me = client.get('/api/me', headers={'Authorization': 'Bearer ' + token}).json()
            profile = _tool_call(client, token, 'knu_student_data_get', {'section': 'profile'})
            data = profile['data']
            candidates = _tool_call(client, token, 'knu_documents_lookup', _curriculum_lookup_args({}))
            detail = candidates['pages'][0]
            explicit = _tool_call(client, token, 'knu_documents_lookup', _curriculum_lookup_args({
                'departments':['경영학과'],'admission_year':2024}))
            scoped = _tool_call(client, token, 'knu_documents_search', {
                'query':'전공 프로그래밍', 'scope':{'type':'curriculum'}})
            excluded = _tool_call(client, token, 'knu_documents_search', {
                'query':'교과과정','keywords':['교과과정'],'scope':{'type':'academic'}})
        assert me['year'] == data['year'] == 1
        assert me['admission_year'] == data['admission_year'] == 2022
        assert candidates['personalization']['profile_admission_year'] == 2022
        assert [row['content_id'] for row in candidates['pages']] == [own]
        assert [row['content_id'] for row in scoped['pages']] == [own]
        assert scoped['retrieval_method'] == 'curriculum_keyword'
        assert detail['content'] == original + '\n' and '4-2' in detail['content']
        assert [row['content_id'] for row in explicit['pages']] == [other]
        assert explicit['personalization']['department'] == '경영학과'
        assert excluded['candidates'] == []
        with psycopg.connect(dsn) as conn:
            assert conn.execute('SELECT posted_at FROM content WHERE content_id=%s', (own,)).fetchone()[0] is None
    finally:
        with psycopg.connect(dsn) as conn:
            conn.execute('DELETE FROM users WHERE student_id=%s', (student,))


def test_multiple_matching_curriculum_pages_remain_whole_and_paginate(hybrid_database, monkeypatch):
    monkeypatch.setattr(curriculum, 'sync_pool', documents.sync_pool)
    dsn, sid, _, _ = hybrid_database
    bodies = ['A'*5000, 'B'*8990+' 전공 필수 18학점', 'C'*12000]
    with psycopg.connect(dsn) as conn:
        for page, body in enumerate(bodies, 1):
            cid = make(conn, sid, f'교과과정 이어지는 페이지 {page}', body, kind='academic')
            conn.execute("UPDATE source SET department='컴퓨터공학과' WHERE source_id=(SELECT source_id FROM content WHERE content_id=%s)", (cid,))
            conn.execute('UPDATE content SET content=%s,extra=%s WHERE content_id=%s', (body, Jsonb({
                'retrieval_mode':'curriculum_sql','source_pdf_url':'https://example.test/one.pdf',
                'source_sha256':'0'*64,'page_count':3,'curriculum':{
                    'page_number':page,'year_label':'2021~2024학년도 입학자 적용',
                    'admission_year_start':2021,'admission_year_end':2024,'range_basis':'explicit_range'}}), cid))
    from editorial_fixtures import approve_curriculum_fixtures
    with psycopg.connect(dsn) as approval_conn:
        approve_curriculum_fixtures(approval_conn)
    first = curriculum.get_curriculum_pages('컴퓨터공학과',2022,limit=4,max_chars=24000)
    second = curriculum.get_curriculum_pages('컴퓨터공학과',2022,offset=first['next_offset'],limit=4,max_chars=24000)
    assert first['total'] == second['total'] == 3
    assert [p['content'] for p in first['pages']+second['pages']] == bodies
    assert first['next_offset'] == 2 and second['next_offset'] is None
    ranked = curriculum.get_curriculum_pages('컴퓨터공학과',2022,limit=1,query='전필 이수 학점')
    assert ranked['total'] == 3 and [row['page_number'] for row in ranked['pages']] == [2]
    small = curriculum.get_curriculum_pages('컴퓨터공학과',2022,max_chars=6000)
    assert [p['content'] for p in small['pages']] == bodies[:1] and small['next_offset'] == 1
    blocked = curriculum.get_curriculum_pages('컴퓨터공학과',2022,offset=1,max_chars=6000)
    assert blocked['status'] == 'page_exceeds_budget' and blocked['omitted_page']['required_chars'] == len(bodies[1])
