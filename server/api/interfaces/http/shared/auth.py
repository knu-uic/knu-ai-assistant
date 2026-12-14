"""Authentication routes shared by the React web app and Codmes."""

from functools import partial

import anyio
from fastapi import APIRouter, BackgroundTasks, Depends, HTTPException, Request, Response
from redis.exceptions import RedisError

from api.auth_sessions import has_todo_password, migrate_todo_password, save_todo_password
from api.deps import (
    create_portal_access_token,
    decode_access_token,
    portal_session_id,
    portal_student_id,
    require_user,
    revoke_access_token,
)
from api.ratelimit import limiter, user_or_ip
from interfaces.http.schemas.auth import (
    CanvasLoginRequest,
    CanvasTokenSyncRequest,
    PortalLoginRequest,
    SchoolCredentialsRequest,
    TokenResponse,
    DeviceLoginRequest,
)
from config import RATE_LIMIT_AUTH, RATE_LIMIT_READ

router = APIRouter()


@router.post("/auth/device-login", response_model=TokenResponse)
@limiter.limit(RATE_LIMIT_AUTH)
async def device_login(request: Request, req: DeviceLoginRequest) -> TokenResponse:
    from sync.device_identity import verify_device_identity, SchoolSessionRejected
    from db.users import get_user, upsert_user
    try:
        identity = await anyio.to_thread.run_sync(partial(verify_device_identity, req.student_id, req.lms_cookie.get_secret_value()))
    except SchoolSessionRejected:
        raise HTTPException(status_code=401, detail="학교 로그인 세션이 만료되었거나 학번이 일치하지 않습니다.") from None
    except RuntimeError as error:
        raise HTTPException(status_code=502, detail=str(error)) from None
    if await anyio.to_thread.run_sync(partial(get_user, req.student_id)) is None:
        await anyio.to_thread.run_sync(partial(upsert_user, student_id=req.student_id, name=identity["name"], major="", year=None))
    return TokenResponse(access_token=create_portal_access_token(req.student_id))


@router.post("/auth/canvas-login", response_model=TokenResponse)
@limiter.limit(RATE_LIMIT_AUTH)
async def canvas_login(request: Request, response: Response) -> TokenResponse:
    from db.users import get_user, upsert_user
    from sync.device_identity import SchoolSessionRejected, verify_canvas_token

    try:
        body = CanvasLoginRequest.model_validate(await request.json())
    except ValueError:
        raise HTTPException(status_code=422, detail="Canvas 로그인 요청을 확인해주세요.") from None
    try:
        identity = await anyio.to_thread.run_sync(
            verify_canvas_token, body.student_id, body.credential.token.get_secret_value(),
        )
    except SchoolSessionRejected:
        raise HTTPException(status_code=401, detail="Canvas 토큰이 만료되었거나 학번이 일치하지 않습니다.") from None
    except RuntimeError as error:
        raise HTTPException(status_code=502, detail=str(error)) from None
    if await anyio.to_thread.run_sync(get_user, body.student_id) is None:
        await anyio.to_thread.run_sync(
            partial(upsert_user, student_id=body.student_id, name=identity["name"], major="", year=None),
        )
    response.headers["Cache-Control"] = "no-store"
    return TokenResponse(access_token=create_portal_access_token(body.student_id))

@router.post("/auth/portal-login", response_model=TokenResponse)
@limiter.limit(RATE_LIMIT_AUTH)
async def portal_login(
    request: Request,
    req: PortalLoginRequest,
    background_tasks: BackgroundTasks,
) -> TokenResponse:
    """Authenticate Codmes directly with the university portal account."""
    from sync.portal_auth import (
        PortalLoginRejected,
        authenticate_portal,
        mark_portal_sync_started,
        save_portal_identity,
        sync_university_data,
    )
    from api.sessions import save_portal_session

    student_id = req.student_id.strip()
    try:
        portal_auth = await anyio.to_thread.run_sync(
            partial(authenticate_portal, student_id, req.password)
        )
    except PortalLoginRejected as error:
        raise HTTPException(status_code=401, detail=str(error)) from error
    if portal_auth is None:
        raise HTTPException(
            status_code=401,
            detail="공주대 포털 학번 또는 비밀번호를 확인해주세요.",
        )
    await anyio.to_thread.run_sync(
        partial(save_portal_identity, student_id, portal_auth.get("profile"))
    )
    await anyio.to_thread.run_sync(
        partial(save_portal_session, student_id, portal_auth["storage_state"])
    )
    token = create_portal_access_token(student_id)
    if req.automatic_todo_reauth:
        await anyio.to_thread.run_sync(save_todo_password, student_id, req.password)
    mark_portal_sync_started(student_id)
    sync_args = (student_id, portal_auth["storage_state"], req.password, portal_auth.get("profile"))
    background_tasks.add_task(sync_university_data, *sync_args)
    return TokenResponse(access_token=token)


async def _school_student(principal: str = Depends(require_user)) -> str:
    from db.users import get_user

    student_id = portal_student_id(principal)
    if not student_id or not await anyio.to_thread.run_sync(get_user, student_id):
        raise HTTPException(403, "연결된 학생 계정이 필요합니다.")
    return student_id


@router.put("/auth/canvas-token")
@limiter.limit(RATE_LIMIT_AUTH, key_func=user_or_ip)
async def synchronize_canvas_token(
    request: Request, response: Response, student_id: str = Depends(_school_student),
) -> dict:
    from api.sessions import sync_canvas_token

    try:
        body = CanvasTokenSyncRequest.model_validate(await request.json())
    except ValueError:
        raise HTTPException(status_code=422, detail="Canvas 토큰 동기화 요청을 확인해주세요.") from None
    offered = body.credential
    record = {"token": offered.token.get_secret_value(), "issued_at": offered.issued_at} if offered else None
    try:
        selected = await anyio.to_thread.run_sync(sync_canvas_token, student_id, record)
    except RedisError:
        raise HTTPException(status_code=503, detail="Canvas 토큰을 저장하지 못했습니다.") from None
    except RuntimeError as error:
        raise HTTPException(status_code=502, detail=str(error)) from None
    response.headers["Cache-Control"] = "no-store"
    return {"credential": selected}


@router.get("/auth/school-credentials")
@limiter.limit(RATE_LIMIT_READ, key_func=user_or_ip)
async def school_credentials_status(request: Request, student_id: str = Depends(_school_student)) -> dict:
    token = request.headers.get("Authorization", "").partition(" ")[2].strip()
    session_id = portal_session_id(token, student_id)
    if session_id:
        linked = await anyio.to_thread.run_sync(migrate_todo_password, student_id, session_id)
    else:
        linked = await anyio.to_thread.run_sync(has_todo_password, student_id)
    return {"linked": linked}


@router.put("/auth/school-credentials")
@limiter.limit(RATE_LIMIT_AUTH, key_func=user_or_ip)
async def link_school_credentials(request: Request, student_id: str = Depends(_school_student)) -> dict:
    from sync.portal_auth import PortalLoginRejected, authenticate_portal
    from api.sessions import save_portal_session

    try:
        body = SchoolCredentialsRequest.model_validate(await request.json())
    except ValueError:
        raise HTTPException(422, "학교 계정 인증 요청을 확인해주세요.") from None
    try:
        if not body.replace and await anyio.to_thread.run_sync(has_todo_password, student_id):
            return {"linked": True}
        password = body.password.get_secret_value()
        login = await anyio.to_thread.run_sync(authenticate_portal, student_id, password)
        if login is None:
            raise HTTPException(403, "학교 계정 비밀번호를 확인해주세요.")
        # The school login may take a while. Verify the API session again before writing.
        token = request.headers.get("Authorization", "").partition(" ")[2].strip()
        if portal_student_id(await anyio.to_thread.run_sync(decode_access_token, token)) != student_id:
            raise HTTPException(403, "연결된 학생 계정이 필요합니다.")
        await _school_student(f"portal:{student_id}")
        await anyio.to_thread.run_sync(partial(save_todo_password, student_id, password, replace=body.replace))
        await anyio.to_thread.run_sync(save_portal_session, student_id, login["storage_state"])
    except PortalLoginRejected:
        raise HTTPException(403, "학교 계정 비밀번호를 확인해주세요.") from None
    except (RedisError, OSError):
        raise HTTPException(503, "학교 계정을 연결하지 못했습니다.") from None
    return {"linked": True}


@router.post("/auth/logout")
@limiter.limit(RATE_LIMIT_AUTH)
async def logout(request: Request, principal: str = Depends(require_user)) -> dict:
    authorization = request.headers.get("Authorization", "")
    token = authorization.removeprefix("Bearer ").strip()
    return {
        "logged_out": True,
        "session_revoked": revoke_access_token(token, principal),
    }
