from db.pool import sync_pool


def interest_settings_record(revision, keywords, categories, departments, grades, without_keywords) -> dict:
    return {
        "revision": revision or 0,
        "keywords": keywords or [],
        "categories": categories or [],
        "alert_filter": {"departments": departments, "grades": grades, "without_keywords": bool(without_keywords)},
    }


def get_interest_settings(student_id: str) -> dict | None:
    with sync_pool.connection() as conn:
        row = conn.execute("""
            SELECT s.revision, s.keywords, s.categories, s.target_departments, s.target_grades, s.without_keywords
            FROM users u LEFT JOIN client_interest_settings s ON s.account_id = u.preference_account_id
            WHERE u.student_id = %s
        """, (student_id,)).fetchone()
    return interest_settings_record(*row) if row is not None else None


def put_interest_settings(
    student_id: str, revision: int, keywords: list[str], categories: list[str] | None = None,
    alert_filter: dict | None = None,
) -> dict | None:
    departments, grades, without_keywords = (
        (alert_filter["departments"], alert_filter["grades"], alert_filter["without_keywords"])
        if alert_filter is not None else (None, None, None)
    )
    with sync_pool.connection() as conn:
        if revision == 0:
            result = conn.execute("""
                INSERT INTO client_interest_settings
                    (account_id, revision, keywords, categories, target_departments, target_grades, without_keywords)
                SELECT preference_account_id, 1, %s, COALESCE(%s::text[], '{}'), %s, %s, COALESCE(%s, false)
                FROM users WHERE student_id = %s
                ON CONFLICT (account_id) DO NOTHING
                RETURNING revision, keywords, categories, target_departments, target_grades, without_keywords
            """, (keywords, categories, departments, grades, without_keywords, student_id)).fetchone()
        else:
            result = conn.execute("""
                UPDATE client_interest_settings s SET revision = s.revision + 1, keywords = %s,
                    categories = COALESCE(%s::text[], s.categories),
                    target_departments = CASE WHEN %s THEN %s::text[] ELSE s.target_departments END,
                    target_grades = CASE WHEN %s THEN %s::integer[] ELSE s.target_grades END,
                    without_keywords = COALESCE(%s, s.without_keywords)
                FROM users u WHERE u.student_id = %s AND s.account_id = u.preference_account_id AND s.revision = %s
                RETURNING s.revision, s.keywords, s.categories, s.target_departments, s.target_grades, s.without_keywords
            """, (
                keywords, categories, alert_filter is not None, departments, alert_filter is not None, grades,
                without_keywords, student_id, revision,
            )).fetchone()
        return interest_settings_record(*result) if result is not None else None
