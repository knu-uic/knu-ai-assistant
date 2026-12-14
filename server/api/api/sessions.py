"""유저별 LMS 세션을 Redis에 암호화 보관.

세션 = Playwright storage_state(쿠키) + Canvas 토큰. 비밀번호가 아니라
시한부 출입증이며, TTL 만료 후 죽는다. 유출돼도 비밀번호 복원 불가.
암호화는 비밀번호 잡 페이로드와 같은 Fernet 키를 쓴다(api/crypto).
"""
import json

import redis as redis_sync

from api.crypto import decrypt_secret, encrypt_secret
from config import LMS_SESSION_TTL_DAYS, REDIS_URL

_KEY_PREFIX = "lms-session:"
_PORTAL_KEY_PREFIX = "portal-session:"
_CANVAS_KEY_PREFIX = "canvas-token:"


def _client() -> redis_sync.Redis:
    return redis_sync.from_url(REDIS_URL or "redis://localhost:6379")


def _key(username: str) -> str:
    return f"{_KEY_PREFIX}{username}"


def load_session(username: str) -> dict | None:
    """{"storage_state": str, "canvas_token": str|None} 또는 없으면 None."""
    r = _client()
    try:
        raw = r.get(_key(username))
    finally:
        r.close()
    if not raw:
        return None
    token = raw.decode() if isinstance(raw, bytes) else raw
    return json.loads(decrypt_secret(token))


def save_session(username: str, storage_state: str, canvas_token: str | None) -> None:
    payload = json.dumps({"storage_state": storage_state, "canvas_token": canvas_token})
    r = _client()
    try:
        r.set(
            _key(username),
            encrypt_secret(payload),
            ex=LMS_SESSION_TTL_DAYS * 24 * 3600,
        )
    finally:
        r.close()


def load_canvas_token(student_id: str) -> dict | None:
    with _client() as client:
        return _decode_canvas_token(client.get(_CANVAS_KEY_PREFIX + student_id))


def _decode_canvas_token(raw: bytes | None) -> dict | None:
    return json.loads(decrypt_secret(raw.decode())) if raw else None


def sync_canvas_token(student_id: str, offered: dict | None) -> dict | None:
    """Store the newest valid token using a per-student compare-and-set."""
    from time import time_ns

    from redis.exceptions import WatchError
    from sync.device_identity import SchoolSessionRejected, verify_canvas_token

    def checked(record: dict | None) -> dict | None:
        if record is not None:
            try:
                verify_canvas_token(student_id, record["token"])
            except SchoolSessionRejected:
                return None
        return record

    if offered is not None:
        issued_at = min(offered["issued_at"], time_ns() // 1_000_000)
        offered = checked({**offered, "issued_at": issued_at})
    key = _CANVAS_KEY_PREFIX + student_id
    with _client() as client:
        for _ in range(5):
            raw = client.get(key)
            previous = _decode_canvas_token(raw)
            if previous is None:
                legacy = load_session(f"portal:{student_id}")
                if legacy and legacy.get("canvas_token"):
                    previous = {"token": legacy["canvas_token"], "issued_at": 0}
            if offered is not None and previous is not None and offered["token"] == previous["token"]:
                # Re-uploading a token does not turn it into a newly issued one.
                selected = previous
            else:
                stored = checked(previous)
                selected = max(
                    (record for record in (stored, offered) if record is not None),
                    key=lambda record: record["issued_at"],
                    default=None,
                )

            with client.pipeline() as pipe:
                try:
                    pipe.watch(key)
                    if pipe.get(key) != raw:
                        continue
                    if selected == previous and raw is not None and selected is not None:
                        return selected
                    pipe.multi()
                    if selected is None:
                        pipe.delete(key)
                    else:
                        pipe.set(key, encrypt_secret(json.dumps(selected)))
                    pipe.execute()
                    return selected
                except WatchError:
                    continue
    raise RuntimeError("다른 기기에서 Canvas 토큰을 갱신하고 있습니다.")


def _portal_key(student_id: str) -> str:
    return f"{_PORTAL_KEY_PREFIX}{student_id}"


def load_portal_session(student_id: str) -> dict | None:
    """Return the verified portal Playwright storage state, if it is still valid."""
    r = _client()
    try:
        raw = r.get(_portal_key(student_id))
    finally:
        r.close()
    if not raw:
        return None
    token = raw.decode() if isinstance(raw, bytes) else raw
    return json.loads(decrypt_secret(token))


def save_portal_session(student_id: str, storage_state: dict) -> None:
    """Keep the portal session, never the portal password, for later MCP jobs."""
    r = _client()
    try:
        r.set(
            _portal_key(student_id),
            encrypt_secret(json.dumps(storage_state)),
            ex=LMS_SESSION_TTL_DAYS * 24 * 3600,
        )
    finally:
        r.close()


def portal_session_student_ids() -> list[str]:
    """List students with an existing portal session without reading its contents."""
    r = _client()
    try:
        keys = r.scan_iter(match=f"{_PORTAL_KEY_PREFIX}*")
        return [
            (key.decode() if isinstance(key, bytes) else key).removeprefix(_PORTAL_KEY_PREFIX)
            for key in keys
        ]
    finally:
        r.close()


def delete_school_sessions(student_id: str) -> None:
    r = _client()
    try:
        r.delete(_portal_key(student_id), _key(f"portal:{student_id}"), _CANVAS_KEY_PREFIX + student_id)
    finally:
        r.close()
