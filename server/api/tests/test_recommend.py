"""Home candidates and deadlines are prepared without reading user keywords."""
from datetime import date, timedelta

from api.recommend import build_home

TODAY = date(2026, 6, 11)


def _row(url, title, *, content="", posted_at=TODAY, end_date=None, category="academic",
         target=None, department=None, summary=None):
    # get_documents SELECT 순서: url,title,content,posted_at,start_date,end_date,
    # category,target,legacy_topics_placeholder,code,name,kind,department,summary
    return (
        url, title, content, posted_at, None, end_date,
        category, target or [], [], "code", "name", "kind",
        department, summary,
    )


def test_candidate_includes_text_and_ranking_fields():
    rows = [_row("u1", "공지", content="장학금 신청 안내", summary="지원 안내",
                 department="컴퓨터공학과", target=["3학년", "전체"], end_date=TODAY)]
    candidate, = build_home(rows, today=TODAY)["candidates"]
    assert candidate["summary"] == "지원 안내"
    assert "장학금" in candidate["search_text"]
    assert candidate["department"] == "컴퓨터공학과"
    assert candidate["target"] == ["3학년", "전체"]
    assert candidate["days_left"] == 0
    assert candidate["posted_at"] == "2026-06-11"
    assert candidate["end_date"] == "2026-06-11"


def test_build_home_sorts_by_posted_date_and_filters_to_three_months():
    rows = [
        _row("older", "경계일 공지", posted_at=date(2026, 3, 11), end_date=TODAY),
        _row("expired", "지난 인턴 공지", end_date=TODAY - timedelta(days=1)),
        _row("old", "3개월 초과 공지", posted_at=date(2026, 3, 10), end_date=TODAY),
        _row("unknown", "게시일 없는 공지", posted_at=None),
        _row("future", "미래 날짜 공지", posted_at=TODAY + timedelta(days=1)),
        _row("new", "마감일 없는 최신 공지"),
    ]
    out = build_home(rows, today=TODAY)
    assert [r["url"] for r in out["candidates"]] == ["new", "older"]
    assert out["candidates"][0]["days_left"] is None


def test_build_home_deadlines_within_30_days_sorted():
    rows = [
        _row("d5", "A", end_date=TODAY + timedelta(days=5)),
        _row("d2", "B", end_date=TODAY + timedelta(days=2)),
        _row("d40", "C", end_date=TODAY + timedelta(days=40)),  # 30일 초과 제외
    ]
    out = build_home(rows, today=TODAY)
    assert [d["url"] for d in out["deadlines"]] == ["d2", "d5"]
    assert out["deadlines"][0]["d_label"] == "D-2"
