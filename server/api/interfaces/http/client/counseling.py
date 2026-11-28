"""Counseling options, applications, and receipts for signed-in students."""

import logging
from typing import Annotated, Literal
from uuid import UUID

import anyio
from fastapi import APIRouter, Depends, HTTPException, Request
from pydantic import BaseModel, Field, StringConstraints

from api.counseling_requests import confirm_request, create_request, list_requests, with_portal_session
from api.deps import portal_session_id
from api.ratelimit import limiter, user_or_ip
from config import RATE_LIMIT_AUTH, RATE_LIMIT_READ
from interfaces.http.client.chat import _student
from sync.counseling import prepare_online_counseling, CounselingSelectionError

router = APIRouter()
logger = logging.getLogger(__name__)
Mode = Literal["online", "visit"]
Topic = Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=100)]


class CounselingApplication(BaseModel):
    advisor: Topic
    advisor_department: Topic | None = None
    mode: Mode
    date: str | None = Field(None, max_length=32)
    time: str | None = Field(None, max_length=32)
    title: Topic
    content: Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=2000)]
    topics: list[Topic] = Field(min_length=1, max_length=4)


def _session(request: Request, student_id: str) -> str:
    token = request.headers.get("Authorization", "").partition(" ")[2].strip()
    session_id = portal_session_id(token, student_id)
    if not session_id:
        raise HTTPException(401, "학교 계정으로 다시 로그인해주세요.")
    return session_id


@router.get("/me/counseling/options")
@limiter.limit(RATE_LIMIT_READ, key_func=user_or_ip)
async def counseling_options(
    request: Request, advisor: Topic | None = None, mode: Mode = "online", advisor_department: Topic | None = None,
    student_id: str = Depends(_student),
) -> dict:
    session_id = _session(request, student_id)
    try:
        return await anyio.to_thread.run_sync(
            with_portal_session, student_id, session_id,
            lambda state: prepare_online_counseling(
                student_id, state, advisor, mode,
                **({"advisor_department": advisor_department} if advisor_department else {}),
            ),
        )
    except CounselingSelectionError as error:
        raise HTTPException(409, str(error)) from None
    except Exception as error:
        logger.warning("Counseling options could not be loaded (%s)", type(error).__name__)
        raise HTTPException(502, "포털에서 상담 정보를 불러오지 못했습니다. 다시 시도해 주세요.") from None


@router.get("/me/counseling/requests")
@limiter.limit(RATE_LIMIT_READ, key_func=user_or_ip)
async def counseling_history(request: Request, student_id: str = Depends(_student)) -> dict:
    _session(request, student_id)
    return {"items": await anyio.to_thread.run_sync(list_requests, student_id)}


async def _confirm(student_id: str, session_id: str, request_id: UUID) -> dict:
    try:
        result = await anyio.to_thread.run_sync(confirm_request, student_id, session_id, request_id)
    except CounselingSelectionError as error:
        raise HTTPException(409, str(error)) from None
    except Exception as error:
        logger.warning("Counseling confirmation failed (%s)", type(error).__name__)
        raise HTTPException(502, "포털에 연결하지 못했습니다. 잠시 후 다시 시도해 주세요.") from None
    if result is None:
        raise HTTPException(404, "상담 신청을 찾을 수 없습니다.")
    return result


@router.post("/me/counseling/requests")
@limiter.limit(RATE_LIMIT_AUTH, key_func=user_or_ip)
async def submit_counseling(request: Request, application: CounselingApplication, student_id: str = Depends(_student)) -> dict:
    session_id = _session(request, student_id)
    try:
        draft = await anyio.to_thread.run_sync(
            create_request, student_id, application.advisor, application.mode, application.date,
            application.time, application.title, application.content, application.topics, application.advisor_department,
        )
    except ValueError as error:
        raise HTTPException(422, str(error)) from None
    return {**draft, **await _confirm(student_id, session_id, UUID(draft["confirmation_id"]))}


@router.post("/me/counseling/requests/{request_id}/confirm")
@limiter.limit(RATE_LIMIT_AUTH, key_func=user_or_ip)
async def confirm_counseling(request: Request, request_id: UUID, student_id: str = Depends(_student)) -> dict:
    return await _confirm(student_id, _session(request, student_id), request_id)
