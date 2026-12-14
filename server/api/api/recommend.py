"""Provide eligible notice candidates and deadlines for client-side ranking."""
from datetime import date, datetime

from db.schema import _months_ago
from notice_deadlines import notice_today


def _strlist(x) -> list[str]:
    if x is None:
        return []
    if isinstance(x, (list, tuple)):
        return [str(i) for i in x]
    if isinstance(x, str):
        return [s.strip() for s in x.split(",") if s.strip()]
    return []


def _to_date(x):
    if isinstance(x, datetime):
        return x.date()
    if x is None or isinstance(x, date):
        return x
    try:
        return date.fromisoformat(str(x)[:10])
    except ValueError:
        return None


def _row_fields(row) -> dict:
    """row 튜플에서 점수·표시에 필요한 필드만 추출."""
    return {
        "url": row[0],
        "title": row[1] or "",
        "content": row[2] or "",
        "posted_at": _to_date(row[3]),
        "end_date": _to_date(row[5]),
        "category": row[6],
        "target": _strlist(row[7]),
        "department": row[12],
        "summary": (row[13] if len(row) > 13 else None) or "",
    }


def _d_label(end_date, today: date) -> str | None:
    if not end_date:
        return None
    delta = (end_date - today).days
    if delta == 0:
        return "D-DAY"
    return f"D-{delta}" if delta > 0 else f"D+{-delta}"


def _trim(text: str, n: int = 120) -> str:
    text = (text or "").strip().replace("\n", " ")
    return text[:n] + "…" if len(text) > n else text


def build_home(rows, today: date | None = None) -> dict:
    today = today or notice_today()
    cutoff = _months_ago(today, 3)
    fields = [_row_fields(r) for r in rows]
    alive = [f for f in fields if not (f["end_date"] and f["end_date"] < today)]
    recent = [f for f in alive if f["posted_at"] and cutoff <= f["posted_at"] <= today]
    recent.sort(key=lambda f: f["posted_at"], reverse=True)

    candidates = [
        {
            "title": f["title"],
            "url": f["url"],
            "summary": _trim(f["summary"] or f["content"]),
            "search_text": f"{f['summary']} {f['content']}",
            "category": f["category"],
            "department": f["department"],
            "target": f["target"],
            "posted_at": f["posted_at"].isoformat(),
            "end_date": f["end_date"].isoformat() if f["end_date"] else None,
            "d_label": _d_label(f["end_date"], today),
            "days_left": (f["end_date"] - today).days if f["end_date"] else None,
        }
        for f in recent
    ]

    upcoming = [
        f for f in alive
        if f["end_date"] and 0 <= (f["end_date"] - today).days <= 30
    ]
    upcoming.sort(key=lambda f: f["end_date"])
    deadlines = [
        {
            "title": f["title"],
            "url": f["url"],
            "category": f["category"],
            "end_date": f["end_date"].isoformat(),
            "d_label": _d_label(f["end_date"], today),
            "days_left": (f["end_date"] - today).days,
        }
        for f in upcoming[:5]
    ]

    return {"candidates": candidates, "deadlines": deadlines}
