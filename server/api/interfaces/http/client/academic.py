"""Academic reconciliation and change signals for the authenticated student."""
import asyncio
from typing import Annotated, Literal

import anyio
from fastapi import APIRouter, Depends, HTTPException, Request, Response
from fastapi.responses import StreamingResponse
from pydantic import Field, field_validator, model_validator

from api.deps import portal_student_id, require_user
from api.ratelimit import limiter, user_or_ip
from config import RATE_LIMIT_READ
from db.academic import get_academic, save_academic
from interfaces.http.schemas.device_portal import DevicePortalData, PortalGrades, PortalModel, PortalTimetable


router = APIRouter(prefix="/me/academic")

AcademicField = Literal["profile", "timetable", "grade_distribution", "cumulative_grades", "graduation_credits"]
ObservationTime = Annotated[int, Field(strict=True, gt=0, le=253402300799999)]


class AcademicProfile(PortalModel):
    name: str = Field(min_length=1, max_length=50)
    major: str = Field(min_length=1, max_length=50)
    year: int = Field(ge=0, le=12)


class AcademicValues(PortalModel):
    profile: AcademicProfile | None = None
    timetable: list[PortalTimetable] | None = Field(default=None, max_length=10)
    grade_distribution: PortalGrades | None = None
    cumulative_grades: PortalGrades | None = None
    graduation_credits: dict | None = None

    @field_validator("graduation_credits")
    @classmethod
    def valid_credits(cls, value):
        return DevicePortalData.valid_credits(value)


class AcademicUpload(PortalModel):
    observed_at: dict[AcademicField, ObservationTime]
    values: AcademicValues

    @model_validator(mode="after")
    def observations_match(self):
        if self.observed_at.keys() != self.values.model_dump(exclude_none=True).keys():
            raise ValueError("Every academic value must have a matching observation time")
        return self


def student_account(username: str = Depends(require_user)) -> str:
    student_id = portal_student_id(username)
    if not student_id:
        raise HTTPException(status_code=403, detail="연결된 학교 계정의 학사정보만 이용할 수 있습니다.")
    return student_id


@router.get("")
@limiter.limit(RATE_LIMIT_READ, key_func=user_or_ip)
async def academic_snapshot(request: Request, response: Response, student_id: str = Depends(student_account)) -> dict:
    response.headers["Cache-Control"] = "no-store"
    snapshot = await anyio.to_thread.run_sync(get_academic, student_id)
    if snapshot is None:
        raise HTTPException(status_code=401, detail="유효한 학생 계정이 없습니다.")
    return snapshot


@router.put("")
@limiter.limit(RATE_LIMIT_READ, key_func=user_or_ip)
async def reconcile_academic(request: Request, body: AcademicUpload, student_id: str = Depends(student_account)) -> dict:
    if len(body.model_dump_json().encode()) > 2_000_000:
        raise HTTPException(status_code=413, detail="학사정보가 저장 한도를 초과했습니다.")
    snapshot = await anyio.to_thread.run_sync(save_academic, student_id, body.values.model_dump(exclude_none=True),
                                             body.observed_at)
    if snapshot is None:
        raise HTTPException(status_code=401, detail="유효한 학생 계정이 없습니다.")
    return snapshot


@router.get("/events")
@limiter.limit(RATE_LIMIT_READ, key_func=user_or_ip)
async def academic_events(request: Request, student_id: str = Depends(student_account)) -> StreamingResponse:
    async def events():
        async with request.app.state.academic_events.subscribe(student_id) as changes:
            # Listen before sending the first refresh so writes during reconnect cannot be missed.
            yield "data: changed\n\n"
            deadline = asyncio.get_running_loop().time() + 300
            while (remaining := deadline - asyncio.get_running_loop().time()) > 0:
                try:
                    changed = await asyncio.wait_for(changes.get(), timeout=min(20, remaining))
                except TimeoutError:
                    yield ": keep-alive\n\n"
                else:
                    if not changed:
                        return
                    yield "data: changed\n\n"

    return StreamingResponse(events(), media_type="text/event-stream",
                             headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"})
