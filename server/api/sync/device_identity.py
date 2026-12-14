"""Verify a mobile school session without launching a browser or receiving a password."""
import requests

LMS_PROFILE_URL = "https://knulms.kongju.ac.kr/api/v1/users/self/profile"


class SchoolSessionRejected(Exception):
    pass


def verify_device_identity(student_id: str, cookie: str) -> dict:
    return _verify_canvas_identity(student_id, {"Cookie": cookie})


def verify_canvas_token(student_id: str, token: str) -> dict:
    return _verify_canvas_identity(student_id, {"Authorization": f"Bearer {token}"})


def _verify_canvas_identity(student_id: str, authorization: dict[str, str]) -> dict:
    # The destination is fixed. Never follow a redirect carrying the session to another host.
    try:
        response = requests.get(LMS_PROFILE_URL, headers={**authorization, "Accept": "application/json"},
                                timeout=(5, 15), allow_redirects=False)
        if response.status_code in (401, 403) or 300 <= response.status_code < 400:
            raise SchoolSessionRejected()
        response.raise_for_status()
        profile = response.json()
    except SchoolSessionRejected:
        raise
    except (requests.RequestException, ValueError):
        raise RuntimeError("학교 로그인 세션을 확인하지 못했습니다. 잠시 후 다시 시도해주세요.") from None
    if not isinstance(profile, dict):
        raise SchoolSessionRejected()
    identifiers = [str(profile[k]).strip() for k in ("login_id", "sis_user_id", "integration_id") if profile.get(k)]
    # Never substitute the caller's claimed ID when the school omits its identity fields.
    if not identifiers or identifiers[0] != student_id:
        raise SchoolSessionRejected()
    return {"name": str(profile.get("name") or "").strip()[:50] or student_id}
