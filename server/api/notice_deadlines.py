"""Representative notice schedule shared by extraction, browsing and search."""
from datetime import datetime, timedelta, timezone
from typing import Literal


NoticeStatus = Literal["any", "open", "in_progress", "upcoming", "closed"]

_KIND_PRIORITY = {
    "application": 0,
    "document_submission": 0,
    "registration": 0,
    "event": 1,
    "payment": 2,
    "result_announcement": 3,
}
_FALLBACK_PRIORITY = max(_KIND_PRIORITY.values()) + 1
_KST = timezone(timedelta(hours=9))


def notice_today():
    return datetime.now(_KST).date()


def _period_end(period):
    return period.get("ends_on") or (
        period.get("starts_on") if period["kind"] == "result_announcement" else None
    )


def representative_period(periods):
    """Select one schedule from records saved before the single-schedule contract."""
    return max(periods, key=lambda period: (
        -_KIND_PRIORITY.get(period["kind"], _FALLBACK_PRIORITY),
        str(_period_end(period) or ""),
        str(period.get("starts_on") or ""),
    ), default=None)


_END_SQL = """CASE WHEN p.kind = 'result_announcement'
    THEN COALESCE(p.ends_on, p.starts_on) ELSE p.ends_on END"""
NOTICE_PERIOD_JOIN_SQL = f"""LEFT JOIN (
    SELECT p.period_id, p.kind, p.starts_on, ({_END_SQL}) AS ends_on,
           p.ends_on AS stored_ends_on, p.source_text, p.inferred_year, p.notice_id
    FROM notice_period p
) period ON period.notice_id = n.content_id"""


def notice_status_condition(status, as_of):
    if status in {"open", "in_progress"}:
        operator = "IN" if status == "open" else "NOT IN"
        return (
            f"period.kind {operator} ('application', 'document_submission', 'registration') "
            "AND (period.starts_on IS NULL OR period.starts_on<=%s) AND period.ends_on>=%s"
        ), [as_of, as_of]
    if status == "active":
        return (
            "period.period_id IS NOT NULL AND (period.starts_on IS NULL OR period.starts_on<=%s) "
            "AND (period.ends_on IS NULL OR period.ends_on>=%s)"
        ), [as_of, as_of]
    if status == "upcoming":
        return "period.starts_on>%s", [as_of]
    if status == "closed":
        return "period.ends_on<%s", [as_of]
    raise ValueError("잘못된 공지 상태입니다.")


def notice_period_bounds(period):
    return period.starts_on, _period_end(period.model_dump())
