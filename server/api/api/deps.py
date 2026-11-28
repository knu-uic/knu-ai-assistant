"""API 인증 의존성 — 자체 계정(JWT Bearer)과 revocable portal session 검증."""

from datetime import datetime, timezone
import jwt
from fastapi import Depends, HTTPException
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer

from config import AUTH_JWT_SECRET
from api.auth_sessions import (
    create_auth_session,
    is_auth_session_active,
    revoke_auth_session,
)

_bearer = HTTPBearer(auto_error=False)
_PORTAL_SUBJECT_PREFIX = "portal:"


def _secret() -> str:
    # 서버 기동은 막지 않되, 인증 기능 사용 시점에 .env 누락을 명확히 알린다.
    if not AUTH_JWT_SECRET:
        raise RuntimeError(
            "AUTH_JWT_SECRET 환경변수가 설정되지 않았습니다. "
            ".env에 충분히 긴 무작위 문자열로 설정하세요."
        )
    return AUTH_JWT_SECRET


def create_portal_access_token(student_id: str) -> str:
    """Create a revocable, non-expiring token for a portal-verified student."""
    principal = f"{_PORTAL_SUBJECT_PREFIX}{student_id}"
    session_id = create_auth_session(principal)
    return jwt.encode(
        {
            "sub": principal,
            "sid": session_id,
            "iat": int(datetime.now(timezone.utc).timestamp()),
        },
        _secret(),
        algorithm="HS256",
    )


def decode_access_token(token: str) -> str:
    """Validate an API bearer and return its non-empty subject."""
    try:
        payload = jwt.decode(token, _secret(), algorithms=["HS256"])
    except jwt.ExpiredSignatureError:
        raise HTTPException(status_code=401, detail="토큰이 만료되었습니다.")
    except jwt.InvalidTokenError:
        raise HTTPException(status_code=401, detail="유효하지 않은 토큰입니다.")
    subject = str(payload.get("sub") or "").strip()
    if not subject:
        raise HTTPException(status_code=401, detail="유효하지 않은 토큰입니다.")
    if subject.startswith(_PORTAL_SUBJECT_PREFIX):
        session_id = str(payload.get("sid") or "")
        if not is_auth_session_active(session_id, subject):
            raise HTTPException(status_code=401, detail="로그아웃되었거나 유효하지 않은 세션입니다.")
    return subject


def revoke_access_token(token: str, expected_subject: str) -> bool:
    try:
        payload = jwt.decode(token, _secret(), algorithms=["HS256"])
    except jwt.InvalidTokenError:
        return False
    subject = str(payload.get("sub") or "").strip()
    session_id = str(payload.get("sid") or "")
    if subject != expected_subject or not subject.startswith(_PORTAL_SUBJECT_PREFIX):
        return False
    return revoke_auth_session(session_id, subject)


def portal_student_id(principal: str) -> str | None:
    if not principal.startswith(_PORTAL_SUBJECT_PREFIX):
        return None
    student_id = principal[len(_PORTAL_SUBJECT_PREFIX):].strip()
    return student_id or None


def portal_session_id(token: str, student_id: str) -> str | None:
    """Get the signed session ID for this student. Credential reads also check revocation."""
    try:
        payload = jwt.decode(token, _secret(), algorithms=["HS256"])
    except jwt.InvalidTokenError:
        return None
    session_id = payload.get("sid")
    if payload.get("sub") == f"{_PORTAL_SUBJECT_PREFIX}{student_id}":
        return session_id if isinstance(session_id, str) and session_id else None
    return None


def require_user(
    credentials: HTTPAuthorizationCredentials | None = Depends(_bearer),
) -> str:
    """Bearer 토큰을 검증하고 username을 반환한다. 보호 라우터 공용 의존성."""
    if credentials is None:
        raise HTTPException(status_code=401, detail="인증 토큰이 필요합니다.")
    return decode_access_token(credentials.credentials)


def optional_user(
    credentials: HTTPAuthorizationCredentials | None = Depends(_bearer),
) -> str | None:
    """Return the authenticated username when present; allow public read-only routes."""
    if credentials is None:
        return None
    return require_user(credentials)
