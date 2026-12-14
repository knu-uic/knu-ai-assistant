"""로그인 본인 데이터 읽기 (/api/me/*).

React 웹과 Codmes가 공유하며, 포털 JWT의 학번으로만 조회한다.
경로에 학번을 받지 않으므로 타인 데이터 접근이 구조적으로 불가능(IDOR 차단).
"""
import hashlib
import time
from datetime import date
from functools import lru_cache, partial
from uuid import UUID

import anyio
from fastapi import APIRouter, Depends, Header, HTTPException, Request, Response, status

from api.deps import portal_student_id, require_user
from api.ratelimit import limiter, user_or_ip
from api.recommend import build_home
from interfaces.http.schemas.me import (
    FavoritesRequest,
    HomeResponse,
    InterestSettings,
    InterestSettingsUpdate,
    LmsCoursesResponse,
    LmsTasksResponse,
    MeProfile,
    PortalDataResponse,
    TaskDoneRequest,
    TimetableResponse,
)
from config import HIDDEN_NOTICE_SOURCE_CODES, RATE_LIMIT_POLL, RATE_LIMIT_READ
from db.documents import get_documents, home_notice_revision
from db.lms import delete_lms_task, get_lms_courses, get_lms_tasks, set_lms_task_done
from db.users import admission_year_from_student_id, get_user, set_favorite_courses
from db.interest_settings import get_interest_settings, put_interest_settings
from db.users import save_device_portal_data
from interfaces.http.schemas.device_portal import DevicePortalData
from interfaces.http.schemas.notice_push import NoticePushRegistration
from db import notice_push
from notice_deadlines import notice_today
from notice_metadata import canonical_department_name
from workers.notice_push import project_id as notice_push_project

router = APIRouter()


@lru_cache(maxsize=512)
def _cached_home_revision(major: str | None, time_bucket: int) -> str:
    """Share the cheap revision read between active home screens for two seconds."""
    return home_notice_revision(major, HIDDEN_NOTICE_SOURCE_CODES)


def _home_etag(major: str | None, today: date) -> str:
    revision = _cached_home_revision(major, int(time.monotonic() // 2))
    seed = f"home-v2|{today.isoformat()}|{major or ''}|{revision}"
    return f'"home-{hashlib.sha256(seed.encode()).hexdigest()[:24]}"'


async def _linked_student_id(username: str) -> str | None:
    return portal_student_id(username)


def _iso(d) -> str | None:
    return d.isoformat() if d is not None and hasattr(d, "isoformat") else d


@router.get("/me", response_model=MeProfile)
@limiter.limit(RATE_LIMIT_POLL, key_func=user_or_ip)
async def me(request: Request, username: str = Depends(require_user)) -> MeProfile:
    from sync.portal_auth import portal_sync_status

    student_id = await _linked_student_id(username)
    if not student_id:
        # 포털 미연결 — 빈 프로필 (앱은 "포털 연결" 유도)
        return MeProfile()
    user = await anyio.to_thread.run_sync(partial(get_user, student_id))
    if not user:
        sync_status = portal_sync_status(student_id)
        return MeProfile(
            student_id=student_id,
            admission_year=admission_year_from_student_id(student_id),
            portal_linked=True,
            portal_syncing=sync_status["syncing"],
            sync_stage=sync_status["stage"],
            portal_sync_error=sync_status["portal_error"],
            lms_sync_error=sync_status["lms_error"],
        )
    sync_status = portal_sync_status(student_id)
    courses = await anyio.to_thread.run_sync(partial(get_lms_courses, student_id))
    return MeProfile(
        student_id=student_id,
        academic_sync=True,
        name=user.get("name"),
        major=user.get("major"),
        year=user.get("year"),
        admission_year=admission_year_from_student_id(student_id),
        interest_settings=user.get("interest_settings"),
        favorite_courses=user.get("favorite_courses", []),
        portal_linked=bool(user.get("timetable") or user.get("grade_distribution")),
        portal_syncing=sync_status["syncing"],
        sync_stage=sync_status["stage"],
        portal_sync_error=sync_status["portal_error"],
        lms_sync_error=sync_status["lms_error"],
        lms_linked=len(courses) > 0,
    )


@router.get("/me/interest-settings", response_model=InterestSettings)
@limiter.limit(RATE_LIMIT_POLL, key_func=user_or_ip)
async def interest_settings(request: Request, username: str = Depends(require_user)) -> InterestSettings:
    student_id = await _linked_student_id(username)
    settings = await anyio.to_thread.run_sync(get_interest_settings, student_id) if student_id else None
    if settings is None:
        raise HTTPException(status_code=404, detail="설정을 저장할 KNU 계정이 없습니다.")
    return InterestSettings(**settings)


@router.put("/me/interest-settings", response_model=InterestSettings)
@limiter.limit(RATE_LIMIT_READ, key_func=user_or_ip)
async def update_interests(
    request: Request,
    body: InterestSettingsUpdate,
    username: str = Depends(require_user),
) -> InterestSettings:
    student_id = await _linked_student_id(username)
    if not student_id:
        raise HTTPException(status_code=400, detail="포털을 먼저 연결해주세요.")
    settings = await anyio.to_thread.run_sync(
        put_interest_settings, student_id, body.revision, body.keywords, body.categories,
        body.alert_filter.model_dump() if body.alert_filter is not None else None,
    )
    if settings is None:
        raise HTTPException(status_code=409, detail="다른 기기에서 설정이 갱신되었습니다.")
    return InterestSettings(**settings)


@router.put("/me/notice-push/{subscription_id}")
@limiter.limit(RATE_LIMIT_READ, key_func=user_or_ip)
async def register_notice_push(
    request: Request, subscription_id: UUID, body: NoticePushRegistration,
    username: str = Depends(require_user),
) -> dict:
    student_id = await _linked_student_id(username)
    if not student_id:
        raise HTTPException(status_code=403, detail="포털에 연결된 계정이 필요합니다.")
    if not notice_push_project():
        raise HTTPException(status_code=503, detail="서버에서 공지 푸시가 아직 준비되지 않았습니다.")
    departments = sorted({name for raw in body.departments if (name := canonical_department_name(raw.strip()))})
    saved = await anyio.to_thread.run_sync(
        notice_push.register, student_id, subscription_id, body.token, body.notice_scope, departments,
    )
    if not saved:
        raise HTTPException(status_code=404, detail="알림 설정을 저장할 계정을 찾을 수 없습니다.")
    return {"registered": True}


@router.delete("/me/notice-push/{subscription_id}")
@limiter.limit(RATE_LIMIT_READ, key_func=user_or_ip)
async def unregister_notice_push(
    request: Request, subscription_id: UUID, username: str = Depends(require_user),
) -> dict:
    student_id = await _linked_student_id(username)
    if student_id:
        await anyio.to_thread.run_sync(notice_push.unregister, student_id, subscription_id)
    return {"registered": False}


@router.post("/me/lms/favorites", response_model=MeProfile)
@limiter.limit(RATE_LIMIT_READ, key_func=user_or_ip)
async def update_favorites(
    request: Request,
    body: FavoritesRequest,
    username: str = Depends(require_user),
) -> MeProfile:
    student_id = await _linked_student_id(username)
    if not student_id:
        raise HTTPException(status_code=400, detail="포털을 먼저 연결해주세요.")
    await anyio.to_thread.run_sync(partial(set_favorite_courses, student_id, body.favorite_courses))
    return await me(request, username)


@router.post("/me/lms/tasks/{task_id}/done", status_code=204)
@limiter.limit(RATE_LIMIT_READ, key_func=user_or_ip)
async def mark_task_done(
    request: Request,
    task_id: int,
    body: TaskDoneRequest,
    username: str = Depends(require_user),
) -> None:
    student_id = await _linked_student_id(username)
    if not student_id:
        raise HTTPException(status_code=400, detail="포털을 먼저 연결해주세요.")
    # set_lms_task_done은 student_id로 소유권을 확인하므로 타인 task는 영향 없음
    await anyio.to_thread.run_sync(partial(set_lms_task_done, task_id, student_id, body.is_done))


@router.delete("/me/lms/tasks/{task_id}", status_code=204)
@limiter.limit(RATE_LIMIT_READ, key_func=user_or_ip)
async def remove_task(
    request: Request,
    task_id: int,
    username: str = Depends(require_user),
) -> None:
    student_id = await _linked_student_id(username)
    if not student_id:
        raise HTTPException(status_code=400, detail="포털을 먼저 연결해주세요.")
    await anyio.to_thread.run_sync(partial(delete_lms_task, task_id, student_id))


@router.get("/me/timetable", response_model=TimetableResponse)
@limiter.limit(RATE_LIMIT_READ, key_func=user_or_ip)
async def me_timetable(request: Request, username: str = Depends(require_user)) -> TimetableResponse:
    student_id = await _linked_student_id(username)
    if not student_id:
        return TimetableResponse()
    user = await anyio.to_thread.run_sync(partial(get_user, student_id))
    return TimetableResponse(timetable=(user or {}).get("timetable"))


@router.get("/me/portal", response_model=PortalDataResponse)
@limiter.limit(RATE_LIMIT_READ, key_func=user_or_ip)
async def me_portal(request: Request, username: str = Depends(require_user)) -> PortalDataResponse:
    student_id = await _linked_student_id(username)
    if not student_id:
        return PortalDataResponse()
    user = await anyio.to_thread.run_sync(partial(get_user, student_id)) or {}
    return PortalDataResponse(
        grade_distribution=user.get("grade_distribution"),
        cumulative_grades=user.get("cumulative_grades"),
        graduation_credits=user.get("graduation_credits"),
    )


@router.put("/me/portal/device-data", response_model=MeProfile)
@limiter.limit(RATE_LIMIT_READ, key_func=user_or_ip)
async def save_mobile_portal(
    request: Request,
    body: DevicePortalData,
    username: str = Depends(require_user),
    lms_observed_at: int | None = Header(None, alias="X-KNU-LMS-Observed-At", ge=1, le=253402300799999),
    portal_reports_observed_at: int | None = Header(None, alias="X-KNU-Portal-Reports-Observed-At",
                                                   ge=1, le=253402300799999),
) -> MeProfile:
    student_id = await _linked_student_id(username)
    if not student_id or student_id != body.student_id:
        raise HTTPException(status_code=403, detail="로그인한 학생의 학사정보만 저장할 수 있습니다.")
    if len(body.model_dump_json(exclude={"todo_items"})) > 2_000_000:
        raise HTTPException(status_code=413, detail="학사정보가 저장 한도를 초과했습니다.")
    if body.todo_items and len(body.model_dump_json(include={"todo_items"}, exclude_none=True)) > 2_000_000:
        raise HTTPException(status_code=413, detail="할 일 목록이 저장 한도를 초과했습니다.")
    data = body.model_dump(exclude_none=True)
    if lms_observed_at is None and portal_reports_observed_at is None:
        updated = await anyio.to_thread.run_sync(save_device_portal_data, student_id, data)
    else:
        now = time.time_ns() // 1_000_000
        observed = min(lms_observed_at, now) if lms_observed_at is not None else None
        if portal_reports_observed_at is None:
            updated = await anyio.to_thread.run_sync(save_device_portal_data, student_id, data, observed)
        else:
            reports_observed = min(portal_reports_observed_at, now)
            updated = await anyio.to_thread.run_sync(
                save_device_portal_data, student_id, data, observed, reports_observed,
            )
    if not updated:
        raise HTTPException(status_code=401, detail="삭제되었거나 유효하지 않은 계정입니다. 다시 로그인해주세요.")
    return await me(request, username)


@router.get("/me/lms/tasks", response_model=LmsTasksResponse)
@limiter.limit(RATE_LIMIT_READ, key_func=user_or_ip)
async def me_lms_tasks(request: Request, username: str = Depends(require_user)) -> LmsTasksResponse:
    student_id = await _linked_student_id(username)
    if not student_id:
        return LmsTasksResponse()
    # 완료분 포함 — 프론트의 "완료된 작업 표시" 토글이 필터한다
    rows = await anyio.to_thread.run_sync(partial(get_lms_tasks, student_id, True))
    for r in rows:
        r["due_date"] = _iso(r.get("due_date"))
    return LmsTasksResponse(tasks=rows)


@router.get("/me/home", response_model=HomeResponse)
@limiter.limit(RATE_LIMIT_READ, key_func=user_or_ip)
async def me_home(request: Request, response: Response, username: str = Depends(require_user)) -> HomeResponse | Response:
    # 비연동 유저는 관심사·학과 없음 → 마감·전체 기반으로 degrade (빈 화면 방지)
    student_id = await _linked_student_id(username)
    major = None
    if student_id:
        user = await anyio.to_thread.run_sync(partial(get_user, student_id)) or {}
        major = user.get("major")
    today = notice_today()
    etag = await anyio.to_thread.run_sync(_home_etag, major or None, today)
    if request.headers.get("if-none-match") == etag:
        return Response(
            status_code=status.HTTP_304_NOT_MODIFIED,
            headers={"ETag": etag, "Cache-Control": "private, max-age=0"},
        )
    rows = await anyio.to_thread.run_sync(
        partial(
            get_documents,
            major=major if major else None,
            kind="notice",
            limit=60,
            exclude_codes=HIDDEN_NOTICE_SOURCE_CODES,
        )
    )
    data = await anyio.to_thread.run_sync(
        partial(build_home, rows, today=today)
    )
    response.headers["ETag"] = etag
    response.headers["Cache-Control"] = "private, max-age=0"
    return HomeResponse(**data)


@router.get("/me/lms/courses", response_model=LmsCoursesResponse)
@limiter.limit(RATE_LIMIT_READ, key_func=user_or_ip)
async def me_lms_courses(request: Request, username: str = Depends(require_user)) -> LmsCoursesResponse:
    student_id = await _linked_student_id(username)
    if not student_id:
        return LmsCoursesResponse()
    rows = await anyio.to_thread.run_sync(partial(get_lms_courses, student_id))
    return LmsCoursesResponse(courses=rows)
