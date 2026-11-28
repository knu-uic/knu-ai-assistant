import datetime
import psycopg
import pytest
from fastapi.testclient import TestClient
from api.main import app
from api.deps import create_portal_access_token
from test_database_assets import database


def test_notices_maps_rows(monkeypatch):
    fake_rows = [(
        "https://x/1", "장학금 공지", "본문내용",
        datetime.date(2026, 6, 1), datetime.date(2026, 6, 1), datetime.date(2026, 6, 12),
        "장학", ["재학생"], ["장학금", "신청"],
        "KNU", "학생지원과", "notice", None, "신청 요약", 43,
    )]
    import interfaces.http.shared.notices as m
    monkeypatch.setattr(m, "get_documents", lambda **kw: fake_rows)
    with TestClient(app) as client:
        r = client.get("/api/notices?category=장학&limit=5")
    assert r.status_code == 200
    body = r.json()
    assert len(body["notices"]) == 1
    n = body["notices"][0]
    assert n["url"] == "https://x/1"
    assert n["content_id"] == 43
    assert "html" not in n
    assert n["title"] == "장학금 공지"
    assert n["posted_at"] == "2026-06-01"
    assert n["target"] == ["재학생"]
    assert "keywords" not in n
    assert n["source_name"] == "학생지원과"
    assert n["department"] is None
    assert n["deadline_label"] == "마감"
    assert n["deadline_tone"] == "neutral"


def test_notices_empty(monkeypatch):
    import interfaces.http.shared.notices as m
    monkeypatch.setattr(m, "get_documents", lambda **kw: [])
    with TestClient(app) as client:
        r = client.get("/api/notices")
    assert r.status_code == 200
    assert r.json() == {"notices": [], "next_cursor": None}


@pytest.mark.parametrize(("as_of", "label"), [
    (datetime.date(2026, 11, 29), "D-1"),
    (datetime.date(2026, 11, 30), "오늘 마감"),
    (datetime.date(2026, 12, 1), "마감"),
])
def test_notice_deadline_includes_last_day(monkeypatch, as_of, label):
    from api import mappers
    import interfaces.http.shared.notices as notices

    row = list(_row("https://example.test/contest", datetime.datetime(2026, 11, 16)))
    row[5] = datetime.date(2026, 11, 30)
    monkeypatch.setattr(notices, "get_documents", lambda **_: [row])
    monkeypatch.setattr(mappers, "notice_today", lambda: as_of)
    with TestClient(app) as client:
        response = client.get("/api/notices")
    assert response.status_code == 200
    assert response.json()["notices"][0]["deadline_label"] == label


def test_notices_unlinked_scopes_to_common(monkeypatch):
    """미연동 유저 → department='공통'로 조회(타과 공지 제외)."""
    import interfaces.http.shared.notices as m
    captured = {}
    monkeypatch.setattr(m, "get_documents", lambda **kw: captured.update(kw) or [])
    with TestClient(app) as client:
        r = client.get("/api/notices")
    assert r.status_code == 200
    assert captured["kind"] == "notice"
    assert captured["department"] == "공통"
    assert captured["major"] is None


def test_notices_linked_scopes_to_major(monkeypatch):
    """연동 유저 → 학과로 조회(내학과+공통). major 쿼리 미지정 시 자동 해석."""
    import interfaces.http.shared.notices as m
    captured = {}
    monkeypatch.setattr(m, "get_documents", lambda **kw: captured.update(kw) or [])
    monkeypatch.setattr(m, "portal_student_id", lambda principal: "202202165")
    monkeypatch.setattr(m, "get_user", lambda sid: {"major": "컴퓨터공학과"})
    with TestClient(app) as client:
        r = client.get("/api/notices")
    assert r.status_code == 200
    assert captured["major"] == "컴퓨터공학과"
    assert captured["department"] is None


def test_notices_explicit_major_query_wins(monkeypatch):
    """major 쿼리가 명시되면 자동 해석을 건너뛰고 그대로 사용(dart 호환)."""
    import interfaces.http.shared.notices as m
    captured = {}
    monkeypatch.setattr(m, "get_documents", lambda **kw: captured.update(kw) or [])
    # 명시 major가 있으면 사용자 학과 조회를 건너뛴어야 한다.
    monkeypatch.setattr(m, "get_user", lambda sid: (_ for _ in ()).throw(AssertionError("called")))
    with TestClient(app) as client:
        r = client.get("/api/notices?major=경영학과")
    assert r.status_code == 200
    assert captured["major"] == "경영학과"
    assert captured["department"] is None


@pytest.mark.real_auth
def test_notices_portal_session_uses_synced_department(monkeypatch):
    """Codmes plugin의 portal session은 accounts 연결 없이 학번에서 학과를 찾는다."""
    import interfaces.http.shared.notices as m
    captured = {}
    monkeypatch.setattr(m, "get_documents", lambda **kw: captured.update(kw) or [])
    monkeypatch.setattr(m, "get_user", lambda sid: {"major": "컴퓨터공학과"})
    token = create_portal_access_token("202200123")

    with TestClient(app) as client:
        response = client.get(
            "/api/notices",
            headers={"Authorization": f"Bearer {token}"},
        )

    assert response.status_code == 200
    assert captured["major"] == "컴퓨터공학과"
    assert captured["department"] is None


def _row(url: str, sort_ts: datetime.datetime):
    return (
        url, "제목", "본문",
        datetime.date(2026, 6, 1), None, None,
        "장학", [], [],
        "KNU", "학생지원과", "notice", None, None, 43,
        sort_ts,
    )


@pytest.mark.parametrize("canonical", [True, False])
def test_notice_detail_returns_safe_table_html(monkeypatch, canonical):
    from extractors.source_document import web_body_document
    import interfaces.http.shared.notices as notices

    body = ("표 앞\n<table><tr><th colspan='2'>종류</th></tr>"
            "<tr><td>장학</td><td onclick='alert(1)'>전액</td></tr></table>\n표 뒤 <script>unsafe</script>")
    stored = web_body_document(body) if canonical else None
    row = _row("https://school/notice", datetime.datetime(2026, 11, 1))
    requested = []
    monkeypatch.setattr(notices, "get_documents", lambda **kw: requested.append(kw) or [
        (*row, "다른 본문" if canonical else body, stored),
    ])

    with TestClient(app) as client:
        response = client.get("/api/notices/43")

    assert response.status_code == 200
    assert requested[0]["content_id"] == 43 and requested[0]["kind"] == "notice"
    html = response.json()["html"]
    assert html.index("표 앞") < html.index("<table") < html.index("표 뒤")
    assert '<th colspan="2">종류</th>' in html
    assert "<td>전액</td>" in html and "onclick" not in html
    if canonical:
        assert "다른 본문" not in html
    assert "&lt;script" in html


def test_notices_next_cursor_roundtrip(monkeypatch):
    """limit보다 많으면 next_cursor 생성, 그 커서로 재요청 시 디코드 값이 DB 조회에 전달."""
    import interfaces.http.shared.notices as m

    ts = datetime.datetime(2026, 6, 1, 12, 0, 0)
    captured = {}

    def fake_get_documents(**kw):
        captured.update(kw)
        if kw["cursor_ts"] is None:
            # limit+1 = 3행 반환 → 다음 페이지 있음
            return [_row("https://x/1", ts), _row("https://x/2", ts),
                    _row("https://x/3", ts)]
        return [_row("https://x/3", ts)]

    monkeypatch.setattr(m, "get_documents", fake_get_documents)

    with TestClient(app) as client:
        first = client.get("/api/notices?limit=2")
        assert first.status_code == 200
        body = first.json()
        assert len(body["notices"]) == 2
        assert body["next_cursor"] is not None

        second = client.get(f"/api/notices?limit=2&cursor={body['next_cursor']}")

    assert second.status_code == 200
    # 커서가 (마지막 행 sort_ts, url)로 풀려서 DB 조회에 들어갔는지
    assert captured["cursor_ts"] == ts
    assert captured["cursor_url"] == "https://x/2"
    assert second.json()["next_cursor"] is None  # 마지막 페이지


def test_notices_invalid_cursor_400(monkeypatch):
    import interfaces.http.shared.notices as m
    monkeypatch.setattr(m, "get_documents", lambda **kw: [])
    with TestClient(app) as client:
        r = client.get("/api/notices?cursor=%%%not-base64%%%")
    assert r.status_code == 400
    assert "커서" in r.json()["detail"]


def test_default_sort_keeps_deadline_rank_and_date_across_pages(monkeypatch):
    import interfaces.http.shared.notices as m

    first_day = datetime.date(2026, 11, 19)
    next_day = first_day + datetime.timedelta(days=1)
    timestamp = datetime.datetime(2026, 11, 18)
    received = []

    def fake_get_documents(**kwargs):
        received.append(kwargs)
        if kwargs["cursor_ts"] is not None:
            return [(*_row("https://x/closed", timestamp), 0)]
        return [(*_row("https://x/open", timestamp), 1), (*_row("https://x/closed", timestamp), 0)]

    monkeypatch.setattr(m, "get_documents", fake_get_documents)
    clock = iter((first_day, next_day))
    monkeypatch.setattr(m, "notice_today", lambda: next(clock))
    with TestClient(app) as client:
        first = client.get("/api/notices?sort=default&limit=1")
        assert first.status_code == 200
        second = client.get("/api/notices", params={"sort": "default", "limit": 1, "cursor": first.json()["next_cursor"]})

    assert second.status_code == 200
    assert second.json()["notices"][0]["url"] == "https://x/closed"
    assert received[1]["cursor_rank"] == 1
    assert received[1]["cursor_ts"] == timestamp
    assert received[1]["cursor_url"] == "https://x/open"
    assert received[1]["as_of"] == first_day


def test_numbered_notices_apply_filters_before_paging_and_clamp_to_last_page(database):
    db_url, source_id, _, _ = database
    with psycopg.connect(db_url) as conn:
        conn.execute("""
            INSERT INTO content(source_id, content_type, url, title, category_id, content, posted_at, archived_at)
            SELECT %s, 'notice', 'https://example.test/numbered/' || lpad(n::text, 3, '0'),
                   '페이지검증 ' || n, c.category_id, '공지 본문', DATE '2026-11-24',
                   CASE WHEN n >= 65 THEN now() END
            FROM generate_series(0, 67) AS n
            CROSS JOIN category c
            WHERE c.name = '장학'
        """, (source_id,))

    filters = {"limit": 10, "q": "페이지검증", "categories": "장학", "notice_scope": "all"}
    with TestClient(app) as client:
        sixth = client.get("/api/notices", params={**filters, "page": 6, "sort": "posted_asc"})
        last = client.get("/api/notices", params={**filters, "page": 1000, "sort": "posted_asc"})
        recent = client.get("/api/notices", params={**filters, "page": 1, "sort": "default"})
        history = client.get("/api/notices", params={**filters, "page": 1, "time_scope": "historical"})
        empty = client.get("/api/notices", params={**filters, "page": 4, "q": "없는검색결과"})

    for response in (sixth, last, recent, history, empty):
        assert response.status_code == 200, response.text
    assert (sixth.json()["page"], sixth.json()["total_pages"]) == (6, 7)
    assert [int(row["url"].rsplit("/", 1)[-1]) for row in sixth.json()["notices"]] == list(range(50, 60))
    assert (last.json()["page"], last.json()["total_pages"], len(last.json()["notices"])) == (7, 7, 5)
    assert recent.json()["notices"][0]["url"].endswith("/064")
    assert len(history.json()["notices"]) == 3
    assert empty.json() == {"notices": [], "next_cursor": None, "page": 1, "total_pages": 0}
