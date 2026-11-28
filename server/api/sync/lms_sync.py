"""Canvas API 기반 KNU LMS 할 일 동기화."""

from __future__ import annotations

import argparse
import json
import os
import requests
import time
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
from typing import Any
from urllib.parse import urlencode, urlsplit

from dotenv import load_dotenv
from playwright.sync_api import APIRequestContext, sync_playwright

from sync.common import (
    DEFAULT_CURRENT_USER_PATH,
    DEFAULT_LMS_URL,
    DEFAULT_STATE_PATH,
    build_url,
    canvas_token_path,
    read_json,
    write_json,
)
from db import (
    ensure_users_schema,
    get_user,
    upsert_user,
)
from db.lms import save_web_lms
DEFAULT_STUDENT_ID = ""


def _parse_canvas_date(value: str | None) -> date | None:
    if not value:
        return None
    normalized = value.replace("Z", "+00:00")
    try:
        return datetime.fromisoformat(normalized).date()
    except ValueError:
        try:
            return date.fromisoformat(value[:10])
        except ValueError:
            return None


def _request_context(playwright, base_url: str, state_path: Path, *, allow_global_token=True) -> APIRequestContext:
    token = None
    token_path = canvas_token_path(state_path)
    if token_path.exists():
        token = token_path.read_text(encoding="utf-8").strip()
    if not token and allow_global_token:
        token = os.getenv("CANVAS_ACCESS_TOKEN") or os.getenv("KNU_LMS_TOKEN")

    headers = {"Accept": "application/json"}
    storage_state = str(state_path) if state_path.exists() else None

    if token:
        headers["Authorization"] = f"Bearer {token}"

    return playwright.request.new_context(
        base_url=base_url.rstrip("/"),
        extra_http_headers=headers,
        storage_state=storage_state,
    )


def _refresh_learningx_session_with_token(token: str, state_path: Path, lms_url: str) -> bool:
    """Canvas Access Token을 사용해 sessionless_launch API를 쏘고,
    Playwright headless로 해당 URL에 접속하여 LearningX 세션 쿠키(xn_api_token)를 백그라운드 갱신합니다.
    """
    print("[LMS Sync] Canvas 토큰을 사용해 LearningX 세션 쿠키 갱신을 시도합니다...", flush=True)
    try:
        headers = {
            "Authorization": f"Bearer {token}",
            "Accept": "application/json"
        }

        # 1. 수강 중인 임의의 코스 ID 획득
        courses_url = build_url(lms_url, "/api/v1/courses")
        res = requests.get(courses_url, headers=headers, params={"enrollment_state": "active", "per_page": 1}, timeout=10)
        if not res.ok:
            print(f"[LMS Sync] 코스 조회 실패 (Token Invalid 가능성): {res.status_code}", flush=True)
            return False

        courses = res.json()
        if not isinstance(courses, list) or not courses:
            print("[LMS Sync] 활성화된 코스가 없어 갱신할 수 없습니다.", flush=True)
            return False

        course_id = courses[0]["id"]

        # 2. sessionless_launch API 호출
        launch_api_url = build_url(
            lms_url,
            f"/api/v1/courses/{course_id}/external_tools/sessionless_launch",
        )
        launch_res = requests.get(
            launch_api_url,
            headers=headers,
            params={"url": build_url(lms_url, "/learningx/login")},
            timeout=10
        )
        if not launch_res.ok:
            print(f"[LMS Sync] sessionless_launch API 실패: {launch_res.status_code}", flush=True)
            return False

        launch_url = launch_res.json().get("url")
        if not launch_url:
            print("[LMS Sync] Launch URL을 획득하지 못했습니다.", flush=True)
            return False

        # 3. Playwright headless로 Launch URL 접속하여 쿠키 갱신
        with sync_playwright() as p:
            browser = p.chromium.launch(headless=True)
            context_opts = {}
            if state_path.exists():
                context_opts["storage_state"] = str(state_path)
            context = browser.new_context(**context_opts)
            page = context.new_page()

            page.goto(launch_url, wait_until="networkidle", timeout=20000)
            time.sleep(3)  # 쿠키 쓰기 대기

            context.storage_state(path=str(state_path))
            browser.close()

        print("[LMS Sync] Canvas 토큰 기반 LearningX 세션 쿠키 갱신 완료", flush=True)
        return True
    except Exception as e:
        print(f"[LMS Sync] 토큰 기반 세션 갱신 중 예외 발생: {e}", flush=True)
        return False


def _load_state_cookies(state_path: Path, domain: str) -> dict[str, str]:
    state = read_json(state_path)
    cookies: dict[str, str] = {}
    for cookie in state.get("cookies", []):
        cookie_domain = (cookie.get("domain") or "").lstrip(".")
        if domain in cookie_domain:
            cookies[cookie["name"]] = cookie.get("value", "")
    return cookies


def _learningx_session(base_url: str, state_path: Path) -> requests.Session | None:
    cookies = _load_state_cookies(state_path, "knulms.kongju.ac.kr")
    token = cookies.get("xn_api_token")
    if not token:
        return None

    session = requests.Session()
    session.headers.update(
        {
            "Authorization": f"Bearer {token}",
            "Accept": "application/json",
            "Referer": f"{base_url.rstrip('/')}/learningx/lti/modulebuilder",
            "User-Agent": (
                "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) "
                "AppleWebKit/537.36 (KHTML, like Gecko) "
                "Chrome/148.0.0.0 Safari/537.36"
            ),
        }
    )
    for name, value in cookies.items():
        session.cookies.set(name, value, domain="knulms.kongju.ac.kr")
    return session


def _get_json(
    request: APIRequestContext,
    path: str,
    params: dict[str, Any] | None = None,
) -> Any:
    response = request.get(path, params=params or {})
    if not response.ok:
        body = response.text()[:500]
        raise RuntimeError(f"Canvas API 요청 실패: GET {path} -> {response.status} {body}")
    return response.json()


def _get_learningx_modules(
    session: requests.Session,
    base_url: str,
    course_id: int,
) -> list[dict[str, Any]]:
    url = (
        f"{base_url.rstrip('/')}/learningx/api/v1/courses/"
        f"{course_id}/modules?include_detail=true"
    )
    response = session.get(url, timeout=20)
    if not response.ok:
        body = response.text[:500]
        raise RuntimeError(
            f"LearningX API 요청 실패: GET {url} -> {response.status_code} {body}"
        )

    body = response.json()
    if isinstance(body, list):
        return body
    if isinstance(body, dict):
        for key in ("modules", "data", "items", "result"):
            if isinstance(body.get(key), list):
                return body[key]
    return []


def _get_json_doseq(
    request: APIRequestContext,
    path: str,
    params: dict[str, Any] | None = None,
) -> Any:
    """리스트 파라미터를 Canvas가 기대하는 반복 쿼리 형식으로 보낸다."""
    query = urlencode(params or {}, doseq=True)
    target = f"{path}?{query}" if query else path
    response = request.get(target)
    if not response.ok:
        body = response.text()[:500]
        raise RuntimeError(f"Canvas API 요청 실패: GET {path} -> {response.status} {body}")
    return response.json()


def _course_map(request: APIRequestContext) -> dict[int, str]:
    path = "/api/v1/courses"
    target = path + "?" + urlencode({"enrollment_state": "active", "per_page": 100, "include[]": "term"})
    seen = set()
    courses = {}
    for _ in range(100):
        if target in seen:
            raise RuntimeError("활성 과목 조회에 동일한 페이지가 반복되었습니다.")
        seen.add(target)
        response = request.get(target)
        if not response.ok:
            raise RuntimeError(f"활성 과목을 가져오지 못했습니다. ({response.status})")
        rows = response.json()
        if not isinstance(rows, list):
            raise RuntimeError("활성 과목 목록 형식을 확인하지 못했습니다.")
        for row in rows:
            try:
                course_id = int(row["id"])
                if course_id <= 0:
                    raise ValueError
            except (KeyError, TypeError, ValueError) as exc:
                raise RuntimeError("활성 과목의 식별자를 확인하지 못했습니다.") from exc
            courses[course_id] = row.get("name") or row.get("course_code") or f"course_{course_id}"
        links = requests.utils.parse_header_links(response.headers.get("link", ""))
        next_link = next((link["url"] for link in links if link.get("rel") == "next"), None)
        if next_link is None:
            return courses
        parts = urlsplit(next_link)
        if parts.path != path or not parts.query:
            raise RuntimeError("활성 과목의 다음 페이지 주소를 확인하지 못했습니다.")
        target = f"{path}?{parts.query}"
    raise RuntimeError("활성 과목 페이지의 끝을 확인하지 못했습니다.")


def _extract_student_id(profile: dict[str, Any], fallback: str) -> str:
    for key in ("login_id", "sis_user_id", "integration_id"):
        value = str(profile.get(key) or "").strip()
        if value:
            return value
    return fallback


def _sync_user_profile(
    request: APIRequestContext,
    fallback_student_id: str,
    courses: dict[int, str],
) -> tuple[str, dict[str, Any]]:
    profile = _get_json(request, "/api/v1/users/self/profile")
    if not isinstance(profile, dict):
        profile = {}

    student_id = _extract_student_id(profile, fallback_student_id)
    return student_id, profile


def _favorite_courses(request: APIRequestContext) -> list[str] | None:
    try:
        fav_courses = _get_json(request, "/api/v1/users/self/favorites/courses")
        if isinstance(fav_courses, list):
            names = []
            for c in fav_courses:
                name = c.get("name") or c.get("course_code")
                if name:
                    names.append(name.strip())
            return sorted(names)
    except Exception as exc:
        print(f"Canvas 즐겨찾기 과목 동기화 실패: {exc}")
    return None


def _is_done_from_planner(item: dict[str, Any]) -> bool:
    override = item.get("planner_override") or {}
    submissions = item.get("submissions") or {}
    return bool(
        override.get("marked_complete")
        or submissions.get("submitted")
        or submissions.get("excused")
    )


def _task_type_from_plannable(item: dict[str, Any]) -> str:
    plannable_type = (item.get("plannable_type") or "").lower()
    if plannable_type == "quiz":
        return "quiz"
    if "announcement" in plannable_type or "discussion" in plannable_type:
        return "notice"
    return "assignment"


def _sync_planner_items(
    request: APIRequestContext,
    record_task,
    courses: dict[int, str],
    days: int,
) -> int:
    start = datetime.now(timezone.utc) - timedelta(days=7)
    end = datetime.now(timezone.utc) + timedelta(days=days)
    items = _get_json(
        request,
        "/api/v1/planner/items",
        {
            "start_date": start.isoformat().replace("+00:00", "Z"),
            "end_date": end.isoformat().replace("+00:00", "Z"),
            "per_page": 100,
        },
    )
    if not isinstance(items, list):
        return 0

    count = 0
    for item in items:
        plannable_type = (item.get("plannable_type") or "").lower()
        # 이미 _sync_announcements에서 공식 공지를 중복 없이 더 신뢰성 있게 긁어오므로 스킵
        if "announcement" in plannable_type:
            continue

        plannable = item.get("plannable") or {}
        title = (
            item.get("title")
            or plannable.get("title")
            or plannable.get("name")
            or "LMS 항목"
        )
        course_id = item.get("course_id") or plannable.get("course_id")
        course_name = item.get("context_name")
        if not course_name and course_id is not None:
            course_name = courses.get(int(course_id))

        due = (
            plannable.get("due_at")
            or item.get("plannable_date")
            or item.get("todo_date")
        )
        url = item.get("html_url") or plannable.get("html_url")
        if url and url.startswith("/"):
            url = build_url(DEFAULT_LMS_URL, url)

        plannable_id = item.get("plannable_id")
        if plannable_type == "assignment" and plannable_id:
            external_id = f"assignment:{plannable_id}"
        else:
            external_id = "planner:" + str(
                plannable_id
                or item.get("id")
                or url
                or title
            )

        submissions = item.get("submissions") or {}
        submitted = submissions.get("submitted")
        if submitted is None and submissions.get("missing"):
            submitted = False
        record_task(
            task_type=_task_type_from_plannable(item),
            title=title,
            course_id=course_id,
            course_name=course_name,
            due_date=_parse_canvas_date(due),
            due_at=due,
            url=url,
            is_done=_is_done_from_planner(item),
            is_submitted=submitted,
            external_id=external_id,
            raw=item,
        )
        count += 1
    return count


def _sync_todo_items(
    request: APIRequestContext,
    record_task,
    courses: dict[int, str],
) -> int:
    items = _get_json(request, "/api/v1/users/self/todo", {"per_page": 100})
    if not isinstance(items, list):
        return 0

    count = 0
    for item in items:
        assignment = item.get("assignment") or {}
        course = item.get("course") or {}
        title = assignment.get("name") or item.get("title") or "LMS 할 일"
        course_id = course.get("id") or assignment.get("course_id")
        course_name = course.get("name")
        if not course_name and course_id is not None:
            course_name = courses.get(int(course_id))

        url = assignment.get("html_url") or item.get("html_url")
        if url and url.startswith("/"):
            url = build_url(DEFAULT_LMS_URL, url)

        assignment_id = assignment.get("id")
        if assignment_id:
            external_id = f"assignment:{assignment_id}"
        else:
            external_id = "todo:" + str(
                item.get("type")
                or url
                or title
            )

        record_task(
            task_type="assignment",
            title=title,
            course_id=course_id,
            course_name=course_name,
            due_date=_parse_canvas_date(assignment.get("due_at")),
            due_at=assignment.get("due_at"),
            url=url,
            is_done=False,
            is_submitted=False if item.get("type") == "submitting" else None,
            external_id=external_id,
            raw=item,
        )
        count += 1
    return count


def _sync_announcements(
    request: APIRequestContext,
    record_task,
    courses: dict[int, str],
    days: int,
    incomplete: set[str],
) -> int:
    if not courses:
        return 0

    start = (datetime.now(timezone.utc) - timedelta(days=days)).date().isoformat()
    count = 0
    for course_id, fallback_course_name in courses.items():
        try:
            items = _get_json_doseq(
                request,
                "/api/v1/announcements",
                {
                    "context_codes[]": [f"course_{course_id}"],
                    "start_date": start,
                    "per_page": 100,
                },
            )
        except RuntimeError as exc:
            print(f"공지 동기화 건너뜀: course_{course_id} ({exc})")
            incomplete.add("notice")
            continue

        if not isinstance(items, list):
            incomplete.add("notice")
            continue

        for item in items:
            context_course_id = item.get("context_code", "").replace("course_", "")
            course_name = (
                courses.get(int(context_course_id))
                if context_course_id.isdigit()
                else fallback_course_name
            )
            title = item.get("title") or "LMS 공지"
            url = item.get("html_url")
            if url and url.startswith("/"):
                url = build_url(DEFAULT_LMS_URL, url)

            record_task(
                task_type="notice",
                title=title,
                course_name=course_name,
                due_date=_parse_canvas_date(item.get("posted_at")),
                url=url,
                is_done=False,
                external_id="announcement:" + str(item.get("id") or url or title),
                raw=item,
            )
            count += 1
    return count


def _sync_lecture_items(
    request: APIRequestContext,
    record_task,
    courses: dict[int, str],
    learningx: requests.Session | None,
    base_url: str,
    incomplete: set[str],
    *,
    session_path: Path = Path(DEFAULT_STATE_PATH),
) -> int:
    """Collect unwatched lectures for publication together with the other LMS items."""
    if not courses:
        return 0

    count = 0
    for course_id, course_name in courses.items():
        learningx_success = False
        if learningx is not None:
            try:
                modules = _get_learningx_modules(learningx, base_url, course_id)
                learningx_success = True
            except RuntimeError as exc:
                print(f"LearningX 강의 동기화 실패: course_{course_id} ({exc})", flush=True)

                # Canvas 토큰이 있으면 세션 쿠키 백그라운드 갱신 후 1회 재시도
                token_path = canvas_token_path(session_path)
                if token_path.exists():
                    token_val = token_path.read_text(encoding="utf-8").strip()
                    if token_val:
                        if _refresh_learningx_session_with_token(token_val, session_path, base_url):
                            # learningx 세션 객체 쿠키 갱신 및 재생성
                            new_learningx = _learningx_session(base_url, session_path)
                            if new_learningx is not None:
                                try:
                                    print(f"LearningX 강의 동기화 재시도 중: course_{course_id}", flush=True)
                                    modules = _get_learningx_modules(new_learningx, base_url, course_id)
                                    learningx_success = True
                                    # 갱신된 세션 정보를 원래 세션 변수에도 덮어씌워 다음 코스 조회 때 사용되도록 함
                                    learningx = new_learningx
                                except RuntimeError as retry_exc:
                                    print(f"LearningX 강의 동기화 재시도 실패: {retry_exc}", flush=True)

                if not learningx_success:
                    print(f"LearningX 강의 동기화 최종 실패(Canvas API 폴백 시도): course_{course_id}", flush=True)
                    learningx_success = False

            if learningx_success:
                for module in modules:
                    module_name = module.get("title") or ""
                    for item in module.get("module_items") or []:
                        if item.get("content_type") != "attendance_item":
                            continue
                        if item.get("completed") is True:
                            continue
                        if item.get("attendance_status") == "attendance":
                            continue

                        # content_type 이 mp4, movie, readystream 이 아닌 것은 스킵 (pdf, file 등 가짜 강의 필터링)
                        content_data = item.get("content_data") or {}
                        item_content_data = content_data.get("item_content_data") or {}
                        file_type = str(item_content_data.get("content_type") or "").lower()
                        if file_type not in ("mp4", "movie", "readystream"):
                            continue

                        item_id = item.get("module_item_id")
                        if item_id is None:
                            continue

                        item_title = item.get("title") or "동영상 강의"
                        title = f"{module_name} · {item_title}" if module_name else item_title
                        url = f"{base_url.rstrip('/')}/courses/{course_id}/modules/items/{item_id}"
                        due = content_data.get("due_at")

                        record_task(
                            task_type="lecture",
                            title=title,
                            course_id=course_id,
                            course_name=course_name,
                            due_date=_parse_canvas_date(due),
                            due_at=due,
                            progress=None,
                            url=url,
                            is_done=False,
                            external_id=f"lecture_item:{course_id}:{item_id}",
                            raw=item,
                        )
                        count += 1
                continue

        modules = None
        try:
            modules = _get_json_doseq(
                request,
                f"/api/v1/courses/{course_id}/modules",
                {
                    "include[]": ["items", "content_details"],
                    "student_id": "self",
                    "per_page": 100,
                },
            )
        except RuntimeError as exc:
            print(f"[lecture probe] {course_name!r} student_id=self 실패 → default로 재시도: {exc}")

        # 2차: 기본 호출(권한 401 등으로 1차 실패시).
        if modules is None:
            try:
                modules = _get_json_doseq(
                    request,
                    f"/api/v1/courses/{course_id}/modules",
                    {
                        "include[]": ["items", "content_details"],
                        "per_page": 100,
                    },
                )
            except RuntimeError as exc:
                print(f"강의 동기화 건너뜀: course_{course_id} ({exc})")
                incomplete.add("lecture")
                continue

        if not isinstance(modules, list):
            incomplete.add("lecture")
            continue

        for module in modules:
            module_name = module.get("name") or ""
            for item in module.get("items") or []:
                if item.get("type") != "ExternalTool":
                    continue
                cr = item.get("completion_requirement")
                # cr 미설정(None/dict 아님) 또는 이미 completed=True 면 skip.
                # cr 없는 영상은 Canvas로 시청 여부 확인 불가하므로 "남은 수강"에
                # 표시하지 않음 (가짜 남은 수강 방지).
                if not isinstance(cr, dict):
                    continue
                if cr.get("completed") is True:
                    continue
                item_id = item.get("id")
                if item_id is None:
                    continue

                item_title = item.get("title") or item.get("name") or "강의 영상"
                title = f"{module_name} · {item_title}" if module_name else item_title
                due = (item.get("content_details") or {}).get("due_at")
                url = item.get("html_url") or f"{DEFAULT_LMS_URL}/courses/{course_id}/modules"

                record_task(
                    task_type="lecture",
                    title=title,
                    course_id=course_id,
                    course_name=course_name,
                    due_date=_parse_canvas_date(due),
                    due_at=due,
                    progress=None,
                    url=url,
                    is_done=False,
                    external_id=f"lecture_item:{course_id}:{item_id}",
                    raw=item,
                )
                count += 1
    return count


def run_lms_sync(
    student_id_arg: str,
    *,
    state_path: Path,
    url: str = DEFAULT_LMS_URL,
    days: int = 45,
    announcement_days: int = 14,
    on_step=None,
    require_linked_student: bool = False,
) -> dict:
    """저장된 LMS 세션(state_path)으로 Canvas/LearningX 데이터를 동기화.

    on_step: 진행 단계 콜백. 결과 dict는 동기화 건수 요약(success 포함).
    세션 유효성은 호출 측(워커)이 보장한다 — 여기선 state_path를 신뢰한다.
    """
    def _step(msg: str) -> None:
        if on_step:
            try:
                on_step(msg)
            except Exception:
                pass

    ensure_users_schema()
    tasks = {}
    incomplete = set()

    def record_task(**task):
        old = tasks.get(task["external_id"])
        if old:
            for field in ("course_id", "course_name", "due_date", "due_at", "url", "is_submitted"):
                if task.get(field) is None and field in old:
                    task[field] = old[field]
        tasks[task["external_id"]] = task

    with sync_playwright() as p:
        _step("LMS 접속 중")
        observed_at = time.time_ns() // 1_000_000
        if require_linked_student:
            from sync.device_identity import SchoolSessionRejected

            request = _request_context(p, url, state_path, allow_global_token=False)
            response = request.get("/api/v1/users/self/profile", max_redirects=0)
            if response.status in (401, 403) or 300 <= response.status < 400:
                raise SchoolSessionRejected()
            if not response.ok:
                raise RuntimeError(f"Canvas profile lookup failed ({response.status})")
            profile = response.json()
            if not isinstance(profile, dict) or _extract_student_id(profile, "") != student_id_arg:
                raise SchoolSessionRejected()
            student_id = student_id_arg
            courses = _course_map(request)
        else:
            request = _request_context(p, url, state_path)
            courses = _course_map(request)
            student_id, profile = _sync_user_profile(request, student_id_arg, courses)
            if get_user(student_id) is None:
                upsert_user(student_id=student_id, name="이름 미설정", major="", year=None)
        learningx = _learningx_session(url, state_path)
        _step("과목 동기화 중")
        course_count = len(courses)
        favorites = _favorite_courses(request)
        _step("할 일 동기화 중")
        todo_count = _sync_todo_items(request, record_task, courses)
        planner_count = _sync_planner_items(request, record_task, courses, days)
        _step("공지 동기화 중")
        announcement_count = _sync_announcements(request, record_task, courses, announcement_days, incomplete)
        _step("강의 동기화 중")
        if require_linked_student:
            lecture_count = _sync_lecture_items(request, record_task, courses, learningx, url, incomplete,
                                               session_path=state_path)
        else:
            lecture_count = _sync_lecture_items(request, record_task, courses, learningx, url, incomplete)
        request.dispose()

    saved = save_web_lms(student_id, observed_at, {
        "courses": [{"course_id": key, "course_name": name} for key, name in courses.items()],
        "tasks": list(tasks.values()),
        "favorite_courses": favorites,
    }, incomplete_types=incomplete)
    message = (
        "LMS 동기화 완료: "
        f"{profile.get('name') or student_id} · "
        f"과목 {course_count}개, planner {planner_count}건, todo {todo_count}건, "
        f"공지 {announcement_count}건, 남은 강의 {lecture_count}건"
    )
    if not saved:
        message = "이미 저장된 최신 LMS 자료를 유지했습니다."
    print(message)
    return {
        "success": True,
        "saved": saved,
        "message": message,
        "student_id": student_id,
        "name": profile.get("name"),
        "login_id": profile.get("login_id"),
        "course_count": course_count,
        "planner_count": planner_count,
        "todo_count": todo_count,
        "announcement_count": announcement_count,
        "lecture_count": lecture_count,
    }


def main() -> int:
    load_dotenv()
    parser = argparse.ArgumentParser(description="Canvas API 기반 LMS 할 일 동기화")
    parser.add_argument("--student-id", default=DEFAULT_STUDENT_ID)
    parser.add_argument("--url", default=os.getenv("KNU_LMS_URL", DEFAULT_LMS_URL))
    parser.add_argument("--state", default=DEFAULT_STATE_PATH)
    parser.add_argument("--current-user-file", default=DEFAULT_CURRENT_USER_PATH)
    parser.add_argument("--days", type=int, default=45, help="앞으로 동기화할 일수")
    parser.add_argument("--announcement-days", type=int, default=14, help="최근 공지 조회 일수")
    args = parser.parse_args()

    state_path = Path(args.state)
    if not state_path.exists() and not (os.getenv("CANVAS_ACCESS_TOKEN") or os.getenv("KNU_LMS_TOKEN")):
        raise SystemExit(
            "저장된 LMS 세션이나 Canvas 토큰이 없습니다. "
            "먼저 `python3 sync/lms_login.py`로 로그인하거나 CANVAS_ACCESS_TOKEN을 설정하세요."
        )

    result = run_lms_sync(
        args.student_id,
        state_path=state_path,
        url=args.url,
        days=args.days,
        announcement_days=args.announcement_days,
    )
    write_json(
        Path(args.current_user_file),
        {
            "student_id": result["student_id"],
            "name": result["name"],
            "login_id": result["login_id"],
        },
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
