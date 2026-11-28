"""Revocable, non-expiring API sessions stored in Redis."""

import hashlib
import secrets

import redis as redis_sync

from api.crypto import decrypt_secret, encrypt_secret
from config import LMS_SESSION_TTL_DAYS, REDIS_URL

_KEY_PREFIX = "auth-session:"
_SCHOOL_PREFIX = "school-todo-login:"
_MIGRATE_SCHOOL_LOGIN = """
if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
local credential = redis.call('GET', KEYS[2])
local ttl = redis.call('PTTL', KEYS[2])
if credential and ttl > 0 then
    redis.call('SET', KEYS[3], credential, 'NX', 'PX', ttl)
    redis.call('DEL', KEYS[2])
end
return redis.call('EXISTS', KEYS[3])
"""


def _client() -> redis_sync.Redis:
    return redis_sync.from_url(REDIS_URL or "redis://localhost:6379")


def _key(session_id: str) -> str:
    digest = hashlib.sha256(session_id.encode()).hexdigest()
    return f"{_KEY_PREFIX}{digest}"


def create_auth_session(principal: str) -> str:
    session_id = secrets.token_urlsafe(32)
    client = _client()
    try:
        client.set(_key(session_id), principal)
    finally:
        client.close()
    return session_id


def is_auth_session_active(session_id: str, principal: str) -> bool:
    if not session_id:
        return False
    client = _client()
    try:
        stored = client.get(_key(session_id))
    finally:
        client.close()
    if isinstance(stored, bytes):
        stored = stored.decode()
    return stored == principal


def revoke_auth_session(session_id: str, principal: str) -> bool:
    if not is_auth_session_active(session_id, principal):
        return False
    client = _client()
    try:
        return bool(client.delete(_key(session_id), _legacy_todo_key(session_id)))
    finally:
        client.close()


def _legacy_todo_key(session_id: str) -> str:
    return f"{_key(session_id)}:todo-login"


def _school_key(student_id: str) -> str:
    return f"{_SCHOOL_PREFIX}{student_id}"


def save_todo_password(student_id: str, password: str, *, replace: bool = True) -> None:
    client = _client()
    try:
        client.set(_school_key(student_id), encrypt_secret(password),
                   nx=not replace, ex=LMS_SESSION_TTL_DAYS * 24 * 3600)
    finally:
        client.close()


def has_todo_password(student_id: str) -> bool:
    client = _client()
    try:
        return bool(client.exists(_school_key(student_id)))
    finally:
        client.close()


def migrate_todo_password(student_id: str, session_id: str) -> bool:
    """Keep the remaining TTL when moving this authenticated session's old credential."""
    client = _client()
    try:
        return bool(client.eval(_MIGRATE_SCHOOL_LOGIN, 3, _key(session_id), _legacy_todo_key(session_id),
                                _school_key(student_id), f"portal:{student_id}"))
    finally:
        client.close()


def load_todo_password(student_id: str, session_id: str) -> str | None:
    client = _client()
    try:
        owner, encrypted = client.mget([_key(session_id), _school_key(student_id)])
    finally:
        client.close()
    if owner == f"portal:{student_id}".encode() and encrypted:
        return decrypt_secret(encrypted.decode())
    return None


def delete_todo_password(student_id: str) -> None:
    client = _client()
    try:
        client.delete(_school_key(student_id))
    finally:
        client.close()
