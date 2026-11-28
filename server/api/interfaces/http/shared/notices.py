"""Notice collection API shared by the React web app and Codmes."""

import base64
import binascii
from datetime import date, datetime
from functools import partial
from typing import Literal

import anyio
from fastapi import APIRouter, Depends, HTTPException, Query, Request

from db.documents import NOTICE_CATEGORIES, get_documents
from db.users import get_user
from api.deps import optional_user, portal_student_id, require_user
from api.ratelimit import limiter, user_or_ip
from interfaces.http.schemas.notices import NoticeDetail, NoticeListResponse, NumberedNoticeListResponse
from api.mappers import notice_from_list_row
from config import HIDDEN_NOTICE_SOURCE_CODES, RATE_LIMIT_READ
from notice_deadlines import notice_today

router = APIRouter()


@router.get("/notices/filter-options")
@limiter.limit(RATE_LIMIT_READ, key_func=user_or_ip)
async def notice_filter_options(request: Request) -> dict:
    from crawlers.registry import collection_sources

    departments = sorted({source["department"] for source in collection_sources()
                          if source["kind"] == "notice"
                          and source["code"] not in HIDDEN_NOTICE_SOURCE_CODES
                          and source["department"] not in (None, "", "공통")})
    return {"categories": list(NOTICE_CATEGORIES), "departments": departments}


async def _resolve_major(username: str) -> str | None:
    """로그인 유저 → 연결된 학번 → 학과. 미연동이면 None."""
    student_id = portal_student_id(username)
    if not student_id:
        return None
    user = await anyio.to_thread.run_sync(partial(get_user, student_id))
    return (user or {}).get("major")


def _encode_cursor(sort_ts: datetime, url: str, *, rank: int | None = None, as_of: date | None = None) -> str:
    raw = f"{sort_ts.isoformat()}|{url}"
    if as_of is not None:
        raw = f"{as_of.isoformat()}|{rank}|{raw}"
    return base64.urlsafe_b64encode(raw.encode()).decode()


def _decode_cursor(cursor: str, ranked: bool) -> tuple[datetime, str, int | None, date | None]:
    raw = base64.urlsafe_b64decode(cursor.encode()).decode()
    rank, as_of = None, None
    if ranked:
        day, rank_text, raw = raw.split("|", 2)
        if rank_text not in ("0", "1"):
            raise ValueError("malformed deadline rank")
        rank, as_of = int(rank_text), date.fromisoformat(day)
    ts, sep, url = raw.partition("|")
    if not sep or not url:
        raise ValueError("malformed cursor")
    return datetime.fromisoformat(ts), url, rank, as_of


@router.get("/notices", response_model=NumberedNoticeListResponse | NoticeListResponse)
@limiter.limit(RATE_LIMIT_READ, key_func=user_or_ip)
async def notices(
    request: Request,
    category: str | None = Query(None),
    major: str | None = Query(None),
    limit: int = Query(20, ge=1, le=100),
    cursor: str | None = Query(None),
    page: int | None = Query(None, ge=1, le=2_147_483_647),
    notice_scope: Literal["all", "common", "department"] | None = Query(None),
    categories: list[str] | None = Query(None),
    departments: list[str] | None = Query(None),
    personalized: bool = Query(False),
    q: str | None = Query(None, max_length=300),
    status: Literal["any", "open", "upcoming", "closed"] = "any",
    time_scope: Literal["current", "historical", "all"] = "current",
    date_from: date | None = Query(None),
    date_to: date | None = Query(None),
    sort: Literal["default", "posted_desc", "posted_asc", "collected_desc", "collected_asc"] = "posted_desc",
    username: str | None = Depends(optional_user),
) -> NoticeListResponse:
    if any(value not in NOTICE_CATEGORIES for value in (categories or [])):
        raise HTTPException(status_code=400, detail="잘못된 공지 카테고리입니다.")
    if date_from and date_to and date_from > date_to:
        raise HTTPException(status_code=400, detail="게시 시작일이 종료일보다 늦습니다.")
    if page is not None and cursor is not None:
        raise HTTPException(status_code=400, detail="페이지 번호와 커서를 함께 사용할 수 없습니다.")
    ranked = sort == "default"
    cursor_ts, cursor_url, cursor_rank = None, None, None
    as_of = notice_today() if ranked else None
    if cursor:
        try:
            cursor_ts, cursor_url, cursor_rank, as_of = _decode_cursor(cursor, ranked)
        except (ValueError, binascii.Error, UnicodeDecodeError):
            raise HTTPException(status_code=400, detail="잘못된 페이지 커서입니다.")

    # Existing clients keep their automatic major scope. The card filter clients
    # send an explicit notice_scope and browse exactly the selected source scope.
    department = None
    if personalized:
        # The mobile feed uses the student's major unless explicitly overridden.
        # With no linked major, show common notices rather than every department.
        major = None
        if not departments:
            resolved = await _resolve_major(username) if username else None
            if resolved:
                departments = [resolved]
            else:
                department = "공통"
    elif notice_scope is None and major is None:
        resolved = await _resolve_major(username) if username else None
        if resolved:
            major = resolved
        else:
            department = "공통"

    # The cursor mode reads one extra row to check whether another page exists.
    rows = await anyio.to_thread.run_sync(
        partial(
            get_documents,
            category=category,
            kind="notice",
            major=major,
            department=department,
            limit=limit if page is not None else limit + 1,
            cursor_ts=cursor_ts,
            cursor_url=cursor_url,
            cursor_rank=cursor_rank,
            exclude_codes=HIDDEN_NOTICE_SOURCE_CODES,
            notice_scope=notice_scope or "all",
            categories=categories,
            departments=departments,
            q=q,
            # The app uses one "진행 중" filter for both applications and other schedules.
            status="active" if status == "open" else status,
            time_scope=time_scope,
            date_from=date_from,
            date_to=date_to,
            sort=sort,
            as_of=as_of,
            **({"page": page} if page is not None else {}),
        )
    )
    if page is not None:
        return NumberedNoticeListResponse(
            notices=[notice_from_list_row(row, as_of=as_of) for row in rows.rows],
            page=rows.page,
            total_pages=rows.total_pages,
        )
    has_more = len(rows) > limit
    rows = rows[:limit]

    next_cursor = None
    if has_more and rows:
        last = rows[-1]
        if ranked:
            next_cursor = _encode_cursor(last[-2], last[0], rank=last[-1], as_of=as_of)
        else:
            next_cursor = _encode_cursor(last[-1], last[0])

    return NoticeListResponse(
        notices=[notice_from_list_row(r, as_of=as_of) for r in rows],
        next_cursor=next_cursor,
    )


@router.get("/notices/{notice_id}", response_model=NoticeDetail)
@limiter.limit(RATE_LIMIT_READ, key_func=user_or_ip)
async def notice_by_id(request: Request, notice_id: int, _username: str = Depends(require_user)) -> NoticeDetail:
    rows = await anyio.to_thread.run_sync(partial(
        get_documents, kind="notice", content_id=notice_id, limit=1,
        time_scope="all", exclude_codes=HIDDEN_NOTICE_SOURCE_CODES,
    ))
    if not rows:
        raise HTTPException(status_code=404, detail="공지를 찾을 수 없습니다.")
    from extractors.source_document import web_body_document
    from office_engine.blocks import render

    row = rows[0]
    body_text, stored_document = row[-2:]
    notice = notice_from_list_row(row[:-2])
    document = stored_document or web_body_document(body_text or notice.content or "")
    return NoticeDetail(**notice.model_dump(), html=render(document))
