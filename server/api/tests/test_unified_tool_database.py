"""Actual PostgreSQL SQL totals and semantic fallback share the public filters."""
from datetime import date, timedelta

import psycopg
from fastapi.testclient import TestClient

from api.main import app
from test_database_assets import database
from test_hybrid_search_database import hybrid_database, make
from test_mcp import _notice_lookup_args
from test_mcp import _tool_call


def test_unified_count_list_keyword_and_semantic_branches_match_same_audience(hybrid_database, monkeypatch):
    from interfaces.mcp import server
    monkeypatch.setattr(server, 'MCP_AUTH_TOKEN', 'unit-mcp-token')
    dsn, sid, _, _ = hybrid_database
    today = date.today()
    expected = set()
    with psycopg.connect(dsn) as conn:
        categories = dict(conn.execute('SELECT name,category_id FROM category').fetchall())
        sources = {department: conn.execute("""INSERT INTO source(code,name,kind,department)
            VALUES (%s,%s,'notice',%s) RETURNING source_id""", (department,department,department)).fetchone()[0]
            for department in ['컴퓨터공학과','경영학과','공통','다른학과']}

        def notice(label, department, grade=None, category='장학', closed=False, audience=None, include=False):
            cid = make(conn, sources[department], '통합조회 '+label, '신청 방법과 조건')
            conn.execute('UPDATE content SET category_id=%s WHERE content_id=%s', (categories[category],cid))
            conn.execute("INSERT INTO notice_period(notice_id,kind,starts_on,ends_on,source_text) VALUES (%s,'application',%s,%s,'원문 접수 기간')",
                (cid,today-timedelta(days=2),today-timedelta(days=1) if closed else today))
            if grade:
                conn.execute("INSERT INTO notice_target(notice_id,kind,value,source_text) VALUES (%s,'grade',%s,'원문 학년')", (cid,str(grade)))
            if audience:
                conn.execute("INSERT INTO notice_target(notice_id,kind,value,source_text) VALUES (%s,'department',%s,'원문 학과')", (cid,audience))
            if include: expected.add(cid)
            return cid

        notice('컴공 4학년','컴퓨터공학과',4,include=True)
        notice('경영 3학년','경영학과',3,category='취업(진로)',include=True)
        common = notice('공통 제한없음','공통',include=True)
        notice('학년 다름','컴퓨터공학과',1)
        notice('분류 다름','경영학과',3,category='일반(기타)')
        notice('마감','컴퓨터공학과',4,closed=True)
        notice('다른 게시판','다른학과',3)
        notice('다른 대상','공통',audience='다른학과')
        literal = notice('literal%_','컴퓨터공학과',4)
        notice('literalZZ','컴퓨터공학과',4)
        # The two literal fixtures are not part of the first keyword's audience.
        conn.execute("UPDATE content SET title=replace(title,'통합조회 ','문자조회 ') WHERE content_id=%s OR title LIKE '통합조회 literalZZ'", (literal,))
        # Hide these two from broad fallback without deleting their keyword text.
        conn.execute('UPDATE content SET archived_at=now() WHERE content_id=%s OR title=%s', (literal,'문자조회 literalZZ'))

    filters = {'content_type':'notice','departments':['경영학과','컴퓨터공학과'],
               'grades':[3,4],'categories':['장학','취업(진로)'],'status':'open'}
    with TestClient(app) as client:
        count = _tool_call(client,'unit-mcp-token','knu_documents_lookup', _notice_lookup_args({'include_items':False,**filters}))
        first = _tool_call(client,'unit-mcp-token','knu_documents_lookup', _notice_lookup_args({'limit':2,**filters}))
        second = _tool_call(client,'unit-mcp-token','knu_documents_lookup', _notice_lookup_args({'limit':2,'offset':first['next_offset'],**filters}))
        for keywords in [['통합조회'], [], ['키워드결과없음']]:
            result = _tool_call(client,'unit-mcp-token','knu_documents_search', {'query':'신청 방법','keywords':keywords,'scope':_notice_lookup_args(filters)['scope']})
            assert {row['content_id'] for row in result['candidates']} == expected
            assert result['semantic_fallback'] == (keywords == ['키워드결과없음'])
        exact = _tool_call(client,'unit-mcp-token','knu_documents_lookup', _notice_lookup_args({
            'include_items':False,'content_type':'notice','time_scope':'all','keywords':['literal%_']}))
    assert count['total'] == first['total'] == second['total'] == 3
    assert count['items'] == [] and count['returned'] == 0 and count['next_offset'] is None
    assert count['operation'] == 'list' and count['include_items'] is False
    assert first['include_items'] is True and first['filters'] == count['filters']
    assert {row['id'] for row in first['items']+second['items']} == expected
    assert first['next_offset'] == 2 and second['next_offset'] is None
    assert exact['total'] == 1
