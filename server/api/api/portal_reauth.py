"""Recover a portal session for the owner of an active KNU login."""

from api.auth_sessions import load_todo_password, migrate_todo_password
from api.sessions import save_portal_session
from sync.portal_auth import PortalLoginRejected, authenticate_portal


def reconnect_portal(student_id: str, session_id: str | None) -> dict | None:
    if not session_id:
        return None
    migrate_todo_password(student_id, session_id)
    password = load_todo_password(student_id, session_id)
    if not password:
        return None
    try:
        login = authenticate_portal(student_id, password)
    except PortalLoginRejected:
        return None
    if not login:
        return None
    state = login["storage_state"]
    save_portal_session(student_id, state)
    return state
