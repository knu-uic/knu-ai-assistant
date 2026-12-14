"""Merge academic observations while holding the student's row lock."""
from __future__ import annotations

import json
import time

from psycopg import sql
from psycopg.types.json import Jsonb

from db.pool import sync_pool


_COLUMNS = {
    "timetable": "timetable",
    "grade_distribution": "grade_distribution_json",
    "cumulative_grades": "cumulative_grades_json",
    "graduation_credits": "graduation_credits",
}
_SNAPSHOT = """SELECT academic_observed_at, name, major, year,
    timetable, grade_distribution_json, cumulative_grades_json, graduation_credits
    FROM users WHERE student_id=%s"""


def _snapshot(row) -> dict:
    observed_at, name, major, year, *data = row
    values = dict(zip(_COLUMNS, data))
    for field, value in values.items():
        if isinstance(value, str):
            try:
                values[field] = json.loads(value)
            except ValueError:
                values[field] = None
    if any(value is not None for value in (name, major, year)) or "profile" in observed_at:
        values["profile"] = {"name": name, "major": major, "year": year}
    return {"observed_at": observed_at, "values": values}


def get_academic(student_id: str) -> dict | None:
    with sync_pool.connection() as conn:
        row = conn.execute(_SNAPSHOT, (student_id,)).fetchone()
        return _snapshot(row) if row is not None else None


def merge_academic(conn, student_id: str, values: dict, observed_at: dict[str, int], *, edit_profile=False) -> dict | None:
    row = conn.execute(_SNAPSHOT + " FOR UPDATE", (student_id,)).fetchone()
    if row is None:
        return None
    current = _snapshot(row)
    timestamps = dict(current["observed_at"])
    now = time.time_ns() // 1_000_000
    if edit_profile:
        observed_at = {"profile": max(now, timestamps.get("profile", 0) + 1)}
    writes = {}
    processed = []
    for field, stamp in observed_at.items():
        value = values.get(field)
        if value is None or (stamp > now and not edit_profile):
            continue
        processed.append(field)
        if stamp <= timestamps.get(field, 0):
            continue
        timestamps[field] = stamp
        if field == "profile":
            writes.update({key: value[key] for key in ("name", "major", "year")})
        else:
            writes[_COLUMNS[field]] = Jsonb(value)
    if writes:
        writes["academic_observed_at"] = Jsonb(timestamps)
        assignments = sql.SQL(", ").join(sql.SQL("{}=%s").format(sql.Identifier(key)) for key in writes)
        conn.execute(sql.SQL("UPDATE users SET {} WHERE student_id=%s").format(assignments),
                     (*writes.values(), student_id))
        current = _snapshot(conn.execute(_SNAPSHOT, (student_id,)).fetchone())
    return {**current, "processed": processed}


def save_academic(student_id: str, values: dict, observed_at: dict[str, int]) -> dict | None:
    with sync_pool.connection() as conn:
        return merge_academic(conn, student_id, values, observed_at)


def edit_academic_profile(student_id: str, profile: dict) -> bool:
    with sync_pool.connection() as conn:
        return merge_academic(conn, student_id, {"profile": profile}, {}, edit_profile=True) is not None
