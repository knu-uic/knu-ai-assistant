from __future__ import annotations

import json

from db.pool import sync_pool
from db.interest_settings import interest_settings_record


def admission_year_from_student_id(student_id: str | None) -> int | None:
    """KNU 학번의 앞 네 자리는 입학연도다. 현재 학년과 독립적으로 계산한다."""
    value = str(student_id or "").strip()
    if not 5 <= len(value) <= 20 or not value.isascii() or not value.isdecimal():
        return None
    year = int(value[:4])
    return year if 1900 <= year <= 2200 else None


def ensure_users_schema():
    with sync_pool.connection() as conn:
        conn.execute("""
            CREATE TABLE IF NOT EXISTS users (
                student_id VARCHAR(20) PRIMARY KEY,
                major VARCHAR(50),
                name VARCHAR(50),
                year INT,
                courses TEXT
            );
        """)
        conn.execute("ALTER TABLE users ADD COLUMN IF NOT EXISTS year INT;")
        conn.execute("ALTER TABLE users ADD COLUMN IF NOT EXISTS favorite_courses TEXT;")
        conn.execute("ALTER TABLE users ADD COLUMN IF NOT EXISTS graduation_credits JSONB;")
        conn.execute("ALTER TABLE users ADD COLUMN IF NOT EXISTS timetable JSONB;")
        conn.execute("ALTER TABLE users ADD COLUMN IF NOT EXISTS grade_distribution_json JSONB;")
        conn.execute("ALTER TABLE users ADD COLUMN IF NOT EXISTS cumulative_grades_json JSONB;")
        conn.commit()


def get_user(student_id: str) -> dict | None:
    with sync_pool.connection() as conn:
        cur = conn.execute(
            """SELECT u.student_id, u.name, u.major, u.year, u.favorite_courses, u.graduation_credits,
                      u.timetable, u.grade_distribution_json, u.cumulative_grades_json,
                      s.revision, s.keywords, s.categories, s.target_departments, s.target_grades, s.without_keywords
               FROM users u LEFT JOIN client_interest_settings s ON s.account_id = u.preference_account_id
               WHERE u.student_id = %s""",
            (student_id,),
        )
        row = cur.fetchone()
    if not row:
        return None
    sid, name, major, year, favorite_courses, graduation_credits, timetable, grade_distribution, cumulative_grades, *settings = row
    if isinstance(graduation_credits, str):
        try:
            graduation_credits = json.loads(graduation_credits)
        except Exception:
            graduation_credits = None
    if isinstance(timetable, str):
        try:
            timetable = json.loads(timetable)
        except Exception:
            timetable = None
    if isinstance(grade_distribution, str):
        try:
            grade_distribution = json.loads(grade_distribution)
        except Exception:
            grade_distribution = None
    if isinstance(cumulative_grades, str):
        try:
            cumulative_grades = json.loads(cumulative_grades)
        except Exception:
            cumulative_grades = None
    return {
        "student_id": sid,
        "name": name,
        "major": major,
        "year": year,
        "admission_year": admission_year_from_student_id(sid),
        "favorite_courses": [s.strip() for s in (favorite_courses or "").split(",") if s.strip()],
        "interest_settings": interest_settings_record(*settings),
        "graduation_credits": graduation_credits,
        "timetable": timetable,
        "grade_distribution": grade_distribution,
        "cumulative_grades": cumulative_grades,
    }


def upsert_user(
    student_id: str,
    name: str | None,
    major: str | None,
    year: int | None,
    favorite_courses: list[str] | None = None,
    graduation_credits: dict | None = None,
    timetable: list | None = None,
    grade_distribution: dict | None = None,
    cumulative_grades: dict | None = None,
):
    favorites_csv = ",".join(favorite_courses) if favorite_courses is not None else None
    credits_json = json.dumps(graduation_credits, ensure_ascii=False) if graduation_credits is not None else None
    timetable_json = json.dumps(timetable, ensure_ascii=False) if timetable is not None else None
    grade_distribution_json = json.dumps(grade_distribution, ensure_ascii=False) if grade_distribution is not None else None
    cumulative_grades_json = json.dumps(cumulative_grades, ensure_ascii=False) if cumulative_grades is not None else None
    with sync_pool.connection() as conn:
        conn.execute("""
            INSERT INTO users (student_id, name, major, year, favorite_courses, graduation_credits, timetable, grade_distribution_json, cumulative_grades_json)
            VALUES (%s, %s, %s, %s, COALESCE(%s, ''), %s, %s, %s, %s)
            ON CONFLICT (student_id) DO UPDATE SET
                name = COALESCE(EXCLUDED.name, users.name),
                major = COALESCE(EXCLUDED.major, users.major),
                year = COALESCE(EXCLUDED.year, users.year),
                favorite_courses = CASE WHEN EXCLUDED.favorite_courses IS NOT NULL AND EXCLUDED.favorite_courses <> '' THEN EXCLUDED.favorite_courses ELSE users.favorite_courses END,
                graduation_credits = COALESCE(EXCLUDED.graduation_credits, users.graduation_credits),
                timetable = COALESCE(EXCLUDED.timetable, users.timetable),
                grade_distribution_json = COALESCE(EXCLUDED.grade_distribution_json, users.grade_distribution_json),
                cumulative_grades_json = COALESCE(EXCLUDED.cumulative_grades_json, users.cumulative_grades_json);
        """, (student_id, name, major, year, favorites_csv, credits_json, timetable_json, grade_distribution_json, cumulative_grades_json))
        conn.commit()


def set_favorite_courses(student_id: str, courses: list[str]) -> None:
    favorites_csv = ",".join(courses or [])
    with sync_pool.connection() as conn:
        conn.execute(
            "UPDATE users SET favorite_courses = %s WHERE student_id = %s;",
            (favorites_csv, student_id),
        )
        conn.commit()


def save_device_portal_data(
    student_id: str, data: dict, lms_observed_at: int | None = None,
    portal_reports_observed_at: int | None = None,
) -> bool:
    """Update an existing authenticated student only; a deleted account cannot be recreated."""
    def encoded(key):
        value = data.get(key)
        return json.dumps(value, ensure_ascii=False) if value is not None else None
    with sync_pool.connection() as conn:
        row = conn.execute(
            """UPDATE users SET name=%s, major=%s, year=%s,
                timetable=COALESCE(%s::jsonb, timetable),
                grade_distribution_json=COALESCE(%s::jsonb, grade_distribution_json),
                cumulative_grades_json=COALESCE(%s::jsonb, cumulative_grades_json),
                graduation_credits=COALESCE(%s::jsonb, graduation_credits)
                WHERE student_id=%s RETURNING student_id""",
            (data["name"], data["major"], data["year"], encoded("timetable"), encoded("grade_distribution"),
                encoded("cumulative_grades"), encoded("graduation_credits"), student_id),
        ).fetchone()
        if row is not None and data.get("lms") is not None:
            from db.lms import current_lms_sync, lms_sync_is_current, save_device_lms, store_lms_sync

            state = current_lms_sync(conn, student_id)[0]
            if lms_sync_is_current(state, lms_observed_at, data["synced_at"]):
                save_device_lms(conn, student_id, data["lms"])
                items = data.get("todo_items")
                if items is not None:
                    items = [item for item in items if item["task_type"] != "report"]
                store_lms_sync(conn, student_id, lms_observed_at, data["synced_at"], "app_todo", items)
        if row is not None and data.get("todo_items") is not None:
            timestamp = data["synced_at"]
            snapshot = json.dumps({"synced_at": timestamp, "items": data["todo_items"]}, ensure_ascii=False, default=str)
            conn.execute(
                """UPDATE users SET lms_todo_snapshot=%s::jsonb WHERE student_id=%s
                   AND COALESCE((lms_todo_snapshot->>'synced_at')::bigint, -1) <= %s""",
                (snapshot, student_id, timestamp),
            )
            favorites = (data.get("lms") or {}).get("favorite_courses")
            if portal_reports_observed_at is not None and favorites:
                from db.lms import store_device_reports

                store_device_reports(conn, student_id, portal_reports_observed_at, timestamp,
                                     data["todo_items"], favorites)
        conn.commit()
        return row is not None

__all__ = ["ensure_users_schema", "get_user", "upsert_user", "set_favorite_courses", "admission_year_from_student_id"]
