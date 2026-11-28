"""Verify a school login and refresh the to-do source that needs it."""

from pathlib import Path
from tempfile import TemporaryDirectory

from api.sessions import save_portal_session, save_session
from api.todo_refresh import TodoSource, is_fresh, observed_at
from db.lms import get_lms_todo_snapshot
from db.users import get_user
from sync.device_identity import SchoolSessionRejected
from sync.lms_login import login_with_credentials
from sync.lms_sync import run_lms_sync
from sync.portal_auth import PortalLoginRejected, authenticate_portal
from sync.portal_reports import sync_portal_reports


def refresh_with_password(student_id: str, source: TodoSource, password: str) -> str:
    snapshot = get_lms_todo_snapshot(student_id)
    if is_fresh(observed_at(snapshot, source)):
        return "completed"
    if snapshot is None and get_user(student_id) is None:
        return "needs_reconnect"

    try:
        if source == "portal_reports":
            login = authenticate_portal(student_id, password)
            if login is None:
                return "needs_reconnect"
            storage_state = login["storage_state"]
            sync_portal_reports(student_id, storage_state)
            save_portal_session(student_id, storage_state)
        elif source == "lms":
            with TemporaryDirectory() as directory:
                temporary = Path(directory)
                state = temporary / "lms.json"
                login_with_credentials(student_id, password, state=str(state),
                                       debug_dir=str(temporary / "debug"), generate_access_token=False)
                run_lms_sync(student_id, state_path=state, require_linked_student=True)
                save_session(f"portal:{student_id}", state.read_text(encoding="utf-8"), None)
        else:
            raise ValueError("Unknown to-do source")
    except (SchoolSessionRejected, PortalLoginRejected):
        return "needs_reconnect"
    return "completed"
