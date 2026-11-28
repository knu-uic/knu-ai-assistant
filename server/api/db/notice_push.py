"""Subscriptions and durable, idempotent fan-out for newly saved notices."""

from uuid import UUID

from config import HIDDEN_NOTICE_SOURCE_CODES
from db.pool import sync_pool
from notice_metadata import department_match_names


def register(student_id: str, subscription_id: UUID, token: str, scope: str, departments: list[str]) -> bool:
    with sync_pool.connection() as conn:
        account = conn.execute("SELECT preference_account_id FROM users WHERE student_id = %s", (student_id,)).fetchone()
        if account is None:
            return False
        # A restored app instance or a switch of accounts must not keep the same token subscribed twice.
        conn.execute("DELETE FROM notice_push_subscription WHERE token = %s AND subscription_id <> %s", (token, subscription_id))
        row = conn.execute("""
            INSERT INTO notice_push_subscription AS s (subscription_id, account_id, token, notice_scope, departments)
            VALUES (%s, %s, %s, %s, %s)
            ON CONFLICT (subscription_id) DO UPDATE SET
                token = EXCLUDED.token, notice_scope = EXCLUDED.notice_scope, departments = EXCLUDED.departments
            WHERE s.account_id = EXCLUDED.account_id
            RETURNING subscription_id
        """, (subscription_id, account[0], token, scope, departments)).fetchone()
        if row is None:
            conn.rollback()
            return False
        return True


def unregister(student_id: str, subscription_id: UUID) -> None:
    with sync_pool.connection() as conn:
        conn.execute("""
            DELETE FROM notice_push_subscription s USING users u
            WHERE s.account_id = u.preference_account_id AND u.student_id = %s AND s.subscription_id = %s
        """, (student_id, subscription_id))


def match_events(limit: int = 8) -> int:
    with sync_pool.connection() as conn:
        events = conn.execute("""
            SELECT e.notice_url, e.created_at, n.title, COALESCE(NULLIF(n.body_content, ''), n.content, ''),
                   s.department, s.source_id, cat.name,
                   ARRAY(SELECT value FROM notice_target WHERE notice_id = n.content_id AND kind = 'department'),
                   ARRAY(SELECT value FROM notice_target WHERE notice_id = n.content_id AND kind = 'grade')
            FROM notice_push_event e
            LEFT JOIN published_content n ON n.content_id = e.content_id AND n.url = e.notice_url AND n.archived_at IS NULL
            LEFT JOIN source s ON s.source_id = n.source_id AND s.code <> ALL(%s)
            LEFT JOIN category cat ON cat.category_id = n.category_id
            WHERE e.matched_at IS NULL
            ORDER BY e.created_at LIMIT %s FOR UPDATE OF e SKIP LOCKED
        """, (list(HIDDEN_NOTICE_SOURCE_CODES), limit)).fetchall()
        for url, created, title, body, department, source_id, category, target_departments, target_grades in events:
            # A hidden/deleted notice has no source row; common sources have a nullable department.
            if source_id is not None:
                matching = _matching_subscriptions(
                    conn, created, department, category, target_departments, target_grades, f"{title}\n{body}",
                )
                if matching:
                    conn.execute("""
                        INSERT INTO notice_push_delivery (notice_url, subscription_id)
                        SELECT %s, unnest(%s::uuid[]) ON CONFLICT DO NOTHING
                    """, (url, matching))
            conn.execute("UPDATE notice_push_event SET matched_at = now() WHERE notice_url = %s", (url,))
        return len(events)


def _matching_subscriptions(
    conn, created, department: str | None, category: str | None, target_departments: list[str],
    target_grades: list[str], text: str,
) -> list[UUID]:
    common = department in (None, "", "공통")
    department_names = department_match_names([department]) if department and not common else []
    grade_numbers = [int(grade) for value in target_grades if (grade := value.removesuffix("학년")) in ("1", "2", "3", "4")]
    rows = conn.execute("""
        SELECT s.subscription_id, CASE WHEN p.without_keywords THEN '{}'::text[] ELSE p.keywords END
        FROM notice_push_subscription s JOIN client_interest_settings p USING(account_id)
        JOIN users u ON u.preference_account_id = s.account_id
        CROSS JOIN LATERAL (
            SELECT COALESCE(p.target_departments, ARRAY[btrim(u.major)]) AS departments,
                   COALESCE(p.target_grades, ARRAY[u.year]) AS grades
        ) AS audience
        WHERE s.started_at <= %s
          AND (cardinality(p.categories) > 0 OR cardinality(p.keywords) > 0 OR p.without_keywords)
          AND (cardinality(p.categories) = 0 OR %s = ANY(p.categories))
          AND (
              (%s AND s.notice_scope IN ('all', 'common')) OR
              (NOT %s AND s.notice_scope IN ('all', 'department')
                       AND (cardinality(audience.departments) = 0 OR audience.departments && %s::text[]))
          )
          AND (NOT %s OR cardinality(audience.departments) = 0 OR audience.departments && %s::text[])
          AND (NOT %s OR cardinality(audience.grades) = 0 OR audience.grades && %s::integer[])
    """, (
        created, category, common, common, department_names,
        bool(target_departments), department_match_names(target_departments),
        bool(target_grades), grade_numbers,
    )).fetchall()
    haystack = text.casefold()
    matches = {}
    targets = []
    for subscription_id, words in rows:
        if not words:
            targets.append(subscription_id)
            continue
        for word in words:
            keyword = word.casefold()
            if keyword not in matches:
                matches[keyword] = keyword in haystack
            if matches[keyword]:
                targets.append(subscription_id)
                break
    return targets


def claim_deliveries(limit: int = 100) -> list:
    with sync_pool.connection() as conn:
        return conn.execute("""
            WITH ready AS (
                SELECT d.notice_url, d.subscription_id FROM notice_push_delivery d
                WHERE d.next_attempt <= now()
                ORDER BY d.next_attempt LIMIT %s FOR UPDATE SKIP LOCKED
            )
            UPDATE notice_push_delivery d
            SET attempts = d.attempts + 1, next_attempt = now() + interval '3 minutes'
            FROM ready r JOIN notice_push_subscription s USING(subscription_id)
            JOIN notice_push_event e USING(notice_url)
            LEFT JOIN published_content n ON n.content_id = e.content_id AND n.url = e.notice_url AND n.archived_at IS NULL
            WHERE (d.notice_url, d.subscription_id) = (r.notice_url, r.subscription_id)
            RETURNING d.notice_url, d.subscription_id, d.attempts, s.token, n.content_id, n.title
        """, (limit,)).fetchall()


def finish_deliveries(results: list) -> None:
    with sync_pool.connection() as conn:
        retry, finished = [], []
        for (url, subscription_id, attempts, token, _, _), result in results:
            if result == "unregistered":
                if conn.execute(
                    "DELETE FROM notice_push_subscription WHERE subscription_id = %s AND token = %s RETURNING subscription_id",
                    (subscription_id, token),
                ).fetchone():
                    continue
                result = "retry"  # The token may have changed while the request was in flight.
            key = (url, subscription_id, attempts)
            if result == "retry" and attempts < 8:
                retry.append((min(3600, 30 * 2**attempts), *key))
            else:
                finished.append(key)
        with conn.cursor() as cursor:
            if retry:
                cursor.executemany("""
                    UPDATE notice_push_delivery SET next_attempt = now() + make_interval(secs => %s)
                    WHERE notice_url = %s AND subscription_id = %s AND attempts = %s
                """, retry)
            if finished:
                cursor.executemany("""
                    DELETE FROM notice_push_delivery
                    WHERE notice_url = %s AND subscription_id = %s AND attempts = %s
                """, finished)
