from __future__ import annotations

import json
import re
import unicodedata
from datetime import date, datetime, time, timedelta, timezone

from psycopg.types.json import Jsonb

from db.pool import sync_pool


def upsert_lms_course(student_id: str, course_id: int, course_name: str) -> None:
    with sync_pool.connection() as conn:
        conn.execute("""
            INSERT INTO lms_courses (student_id, course_id, course_name, synced_at)
            VALUES (%s, %s, %s, now())
            ON CONFLICT (student_id, course_id) DO UPDATE SET
                course_name = EXCLUDED.course_name,
                synced_at = now();
        """, (student_id, course_id, course_name))
        conn.commit()


def get_lms_courses(student_id: str) -> list[dict]:
    with sync_pool.connection() as conn:
        rows = conn.execute(
            "SELECT course_id, course_name FROM lms_courses WHERE student_id = %s ORDER BY course_name ASC;",
            (student_id,),
        ).fetchall()
    return [{"course_id": r[0], "course_name": r[1]} for r in rows]


def delete_canvas_lecture_tasks(student_id: str) -> int:
    with sync_pool.connection() as conn:
        cur = conn.execute(
            "DELETE FROM lms_tasks WHERE student_id = %s AND task_type = 'lecture' AND source = 'canvas';",
            (student_id,),
        )
        deleted = cur.rowcount
        conn.commit()
    return deleted


def delete_canvas_notice_tasks(student_id: str) -> int:
    with sync_pool.connection() as conn:
        cur = conn.execute(
            "DELETE FROM lms_tasks WHERE student_id = %s AND task_type = 'notice' AND source = 'canvas';",
            (student_id,),
        )
        deleted = cur.rowcount
        conn.commit()
    return deleted


def get_lms_tasks(student_id: str, include_done: bool = False) -> list[dict]:
    done_clause = "" if include_done else "AND is_done = false"
    query = f"""
        SELECT id, task_type, title, course_name, due_date, progress, url, is_done
        FROM lms_tasks
        WHERE student_id = %s
          {done_clause}
        ORDER BY
          is_done ASC,
          due_date ASC NULLS LAST,
          created_at DESC,
          id ASC;
    """
    with sync_pool.connection() as conn:
        rows = conn.execute(query, (student_id,)).fetchall()

    return [
        {
            "id": row[0],
            "task_type": row[1],
            "title": row[2],
            "course_name": row[3],
            "due_date": row[4],
            "progress": row[5],
            "url": row[6],
            "is_done": row[7],
        }
        for row in rows
    ]


def get_lms_todo_snapshot(student_id: str) -> dict | None:
    with sync_pool.connection() as conn:
        row = conn.execute(
            """SELECT lms_todo_snapshot, lms_sync, portal_report_sync, favorite_courses
               FROM users WHERE student_id=%s""", (student_id,),
        ).fetchone()
    if not row:
        return None
    app, lms, report_sync, favorites = row
    if app is None and lms is None and report_sync is None:
        return None
    course_names = {_portal_course_name(name) for name in (favorites or "").split(",") if name}
    portal = (report_sync or {}).get("portal")
    device_reports = (report_sync or {}).get("device")
    if device_reports is not None and course_names <= set(device_reports["courses"]):
        if portal is None or device_reports["observed_at"] >= portal["observed_at"]:
            portal = device_reports
    lms_items = (lms or {}).get("items")
    app_items = (app or {}).get("items", [])
    reports = [item for item in app_items if item["task_type"] == "report"]
    if portal is not None:
        reports = portal["items"]
        if favorites or lms is not None:
            reports = [item for item in reports if _portal_course_name(item["course_name"]) in course_names]
    items = (lms_items if lms_items is not None else [
        item for item in app_items if item["task_type"] != "report"
    ]) + reports
    return {
        "source": lms["source"] if lms_items is not None else (
            "app_todo" if app is not None else "portal_reports" if portal is not None else "lms_only"
        ),
        "synced_at": max((snapshot or {}).get("synced_at") or 0 for snapshot in (app, lms, portal)),
        "lms_observed_at": (lms or {}).get("observed_at") if lms_items is not None else None,
        "portal_reports_observed_at": (portal or {}).get("observed_at"),
        "has_lms_snapshot": lms_items is not None or app is not None,
        "items": sorted(items, key=lambda item: item.get("deadline_at") or float("inf")),
    }


def _portal_course_name(name: str) -> str:
    name = " ".join(unicodedata.normalize("NFC", name).split())
    return re.sub(r"\s+(\d{1,2})\s*분반$", lambda match: f" {int(match[1]):02d}분반", name)


def store_portal_reports(student_id: str, observed_at: int, items: list[dict]) -> None:
    with sync_pool.connection() as conn:
        _write_portal_reports(conn, student_id, "portal", observed_at, observed_at, items)


def store_device_reports(conn, student_id: str, observed_at: int, synced_at: int,
                         items: list[dict], favorite_courses: list[str]) -> None:
    _write_portal_reports(
        conn, student_id, "device", observed_at, synced_at,
        [item for item in items if item["task_type"] == "report"],
        courses=sorted({_portal_course_name(name) for name in favorite_courses}),
    )


def _write_portal_reports(conn, student_id, source, observed_at, synced_at, items, **extra):
    snapshot = {"observed_at": observed_at, "synced_at": synced_at, "items": items, **extra}
    conn.execute(
        """UPDATE users
           SET portal_report_sync=jsonb_set(COALESCE(portal_report_sync, '{}'::jsonb), ARRAY[%s], %s)
           WHERE student_id=%s AND (
               COALESCE((portal_report_sync -> %s ->> 'observed_at')::bigint, -1),
               COALESCE((portal_report_sync -> %s ->> 'synced_at')::bigint, -1)
           ) <= (%s, %s)""",
        (source, Jsonb(snapshot, dumps=lambda value: json.dumps(value, default=str)), student_id,
         source, source, observed_at, synced_at),
    )


def upsert_lms_task(
    student_id: str,
    task_type: str,
    title: str,
    source: str,
    external_id: str,
    course_name: str | None = None,
    due_date=None,
    progress: int | None = None,
    url: str | None = None,
    is_done: bool = False,
    raw: dict | None = None,
) -> int:
    raw_json = json.dumps(raw or {}, ensure_ascii=False)
    with sync_pool.connection() as conn:
        cur = conn.execute("""
            INSERT INTO lms_tasks
                (
                    student_id, task_type, title, course_name, due_date, progress,
                    url, is_done, source, external_id, synced_at, raw
                )
            VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, now(), %s)
            ON CONFLICT (student_id, source, external_id)
            WHERE external_id IS NOT NULL
            DO UPDATE SET
                task_type = EXCLUDED.task_type,
                title = EXCLUDED.title,
                course_name = EXCLUDED.course_name,
                due_date = EXCLUDED.due_date,
                progress = EXCLUDED.progress,
                url = EXCLUDED.url,
                is_done = EXCLUDED.is_done,
                synced_at = now(),
                raw = EXCLUDED.raw,
                updated_at = now()
            RETURNING id;
        """, (
            student_id,
            task_type,
            title,
            course_name,
            due_date,
            progress,
            url,
            is_done,
            source,
            external_id,
            raw_json,
        ))
        row = cur.fetchone()
        conn.commit()
    assert row is not None
    return row[0]


def set_lms_task_done(task_id: int, student_id: str, is_done: bool) -> None:
    with sync_pool.connection() as conn:
        conn.execute("""
            UPDATE lms_tasks
            SET is_done = %s,
                updated_at = now()
            WHERE id = %s
              AND student_id = %s;
        """, (is_done, task_id, student_id))
        conn.commit()


def delete_lms_task(task_id: int, student_id: str) -> None:
    with sync_pool.connection() as conn:
        conn.execute(
            "DELETE FROM lms_tasks WHERE id = %s AND student_id = %s;",
            (task_id, student_id),
        )
        conn.commit()


__all__ = [
    "upsert_lms_course",
    "get_lms_courses",
    "delete_canvas_lecture_tasks",
    "delete_canvas_notice_tasks",
    "get_lms_tasks",
    "upsert_lms_task",
    "set_lms_task_done",
    "delete_lms_task",
]


def save_device_lms(conn, student_id: str, data: dict, *, web=False, incomplete_types=()) -> None:
    """Write one LMS collection in the caller's user-locked transaction."""
    course_ids = [c["course_id"] for c in data["courses"]]
    conn.execute("DELETE FROM lms_courses WHERE student_id=%s AND NOT (course_id = ANY(%s::bigint[]))", (student_id, course_ids))
    for course in data["courses"]:
        conn.execute("""INSERT INTO lms_courses(student_id,course_id,course_name) VALUES(%s,%s,%s)
            ON CONFLICT(student_id,course_id) DO UPDATE SET course_name=EXCLUDED.course_name, synced_at=now()""",
            (student_id, course["course_id"], course["course_name"]))
    external_ids = [t["external_id"] for t in data["tasks"]]
    if web:
        replace_types = [kind for kind in ("notice", "lecture") if kind not in incomplete_types]
        conn.execute("""DELETE FROM lms_tasks WHERE student_id=%s AND source='canvas'
            AND task_type = ANY(%s::text[]) AND NOT (external_id = ANY(%s::text[]))""",
            (student_id, replace_types, external_ids))
    else:
        conn.execute("DELETE FROM lms_tasks WHERE student_id=%s AND source='canvas' AND NOT (external_id = ANY(%s::text[]))", (student_id, external_ids))
    for task in data["tasks"]:
        conn.execute("""INSERT INTO lms_tasks(student_id,task_type,title,course_name,due_date,progress,url,is_done,source,external_id,synced_at,raw)
            VALUES(%s,%s,%s,%s,%s,%s,%s,%s,'canvas',%s,now(),%s)
            ON CONFLICT(student_id,source,external_id) WHERE external_id IS NOT NULL DO UPDATE SET
            task_type=EXCLUDED.task_type,title=EXCLUDED.title,course_name=EXCLUDED.course_name,due_date=EXCLUDED.due_date,
            progress=EXCLUDED.progress,url=EXCLUDED.url,is_done=EXCLUDED.is_done,synced_at=now(),updated_at=now(),
            raw=CASE WHEN %s THEN EXCLUDED.raw ELSE lms_tasks.raw END""",
            (student_id, task["task_type"], task["title"], task.get("course_name"), task.get("due_date"),
             task.get("progress"), task.get("url"), task["is_done"], task["external_id"],
             Jsonb(task.get("raw") or {}), web))
    if data["favorite_courses"] is not None:
        conn.execute("UPDATE users SET favorite_courses=%s WHERE student_id=%s", (",".join(data["favorite_courses"]), student_id))


def current_lms_sync(conn, student_id: str):
    return conn.execute(
        "SELECT lms_sync, favorite_courses FROM users WHERE student_id=%s FOR UPDATE", (student_id,),
    ).fetchone()


def lms_sync_is_current(current, observed_at, synced_at):
    if current is None:
        return True
    previous = (current or {}).get("observed_at")
    if previous == observed_at:
        return synced_at >= current["synced_at"]
    return observed_at is not None and (previous is None or observed_at > previous)


def store_lms_sync(conn, student_id, observed_at, synced_at, source, items):
    conn.execute("UPDATE users SET lms_sync=%s WHERE student_id=%s",
        (Jsonb({"observed_at": observed_at, "synced_at": synced_at, "source": source, "items": items},
               dumps=lambda value: json.dumps(value, default=str)), student_id))


_KST = timezone(timedelta(hours=9))


def _web_todo_items(tasks, courses, favorites, observed_at):
    items = []
    course_ids = {course["course_id"] for course in courses}
    ids_by_name = {}
    for course in courses:
        ids_by_name.setdefault(course["course_name"], []).append(course["course_id"])
    for task in tasks:
        kind = task["task_type"]
        course_name = task.get("course_name")
        if kind not in {"assignment", "quiz", "lecture"} or course_name not in favorites:
            continue
        course_id = task.get("course_id")
        if isinstance(course_id, str) and course_id.isdecimal():
            course_id = int(course_id)
        if course_id is None:
            matches = ids_by_name.get(course_name, [])
            if len(matches) != 1:
                continue
            course_id = matches[0]
        if course_id not in course_ids:
            continue
        submitted = task.get("is_submitted")
        due_date = task.get("due_date")
        deadline = None
        due_at = task.get("due_at")
        if isinstance(due_at, str) and len(due_at) > 10:
            try:
                deadline = datetime.fromisoformat(due_at)
                if deadline.tzinfo is None:
                    deadline = deadline.replace(tzinfo=_KST)
            except ValueError:
                pass
        if deadline is not None:
            due_date = deadline.astimezone(_KST).date()
        elif due_date is not None:
            day = date.fromisoformat(due_date) if isinstance(due_date, str) else due_date
            deadline = datetime.combine(day + timedelta(days=1), time.min, _KST)
        cutoff = int(deadline.timestamp() * 1000) if deadline is not None else None
        if (cutoff is not None and cutoff <= observed_at
                or kind == "lecture" and (cutoff is None or task["is_done"])
                or cutoff is None and submitted is True):
            continue
        items.append({"key": task["external_id"], "task_type": kind, "title": task["title"],
                      "course_id": course_id, "course_name": course_name, "due_date": due_date,
                      "url": task.get("url"), "progress": task.get("progress"),
                      "is_done": submitted is True or (kind == "lecture" and task["is_done"]),
                      **({"is_submitted": submitted} if submitted is not None else {}),
                      **({"deadline_at": cutoff} if cutoff is not None else {})})
    return items


def save_web_lms(student_id: str, observed_at: int, data: dict, *, incomplete_types=()) -> bool:
    with sync_pool.connection() as conn:
        row = current_lms_sync(conn, student_id)
        if not row or not lms_sync_is_current(row[0], observed_at, observed_at):
            return False
        course_names = {course["course_name"] for course in data["courses"]}
        previous_favorites = data["favorite_courses"] if data["favorite_courses"] is not None else (row[1] or "").split(",")
        favorites = [name for name in previous_favorites if name in course_names]
        save_device_lms(conn, student_id, {**data, "favorite_courses": favorites}, web=True, incomplete_types=incomplete_types)
        items = _web_todo_items(data["tasks"], data["courses"], set(favorites), observed_at)
        if "lecture" in incomplete_types:
            lecture_urls = {item["url"] for item in items if item["task_type"] == "lecture"}
            active_ids = {course["course_id"] for course in data["courses"]}
            items.extend(item for item in ((row[0] or {}).get("items") or [])
                if item["task_type"] == "lecture" and item["course_name"] in favorites and item["course_id"] in active_ids
                and item.get("url") not in lecture_urls and item.get("deadline_at", 0) > observed_at)
        store_lms_sync(conn, student_id, observed_at, observed_at, "web_lms", items)
        conn.commit()
        return True
