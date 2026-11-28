from uuid import uuid4

import psycopg

from test_database_assets import database


def test_new_notice_matches_profile_categories_and_optional_keywords(database, monkeypatch):
    from db import documents, interest_settings, notice_push

    url, common_source, _, _ = database
    monkeypatch.setattr(interest_settings, "sync_pool", documents.sync_pool)
    monkeypatch.setattr(notice_push, "sync_pool", documents.sync_pool)
    prefix = f"https://example.test/push/{uuid4()}/"
    cases = {
        "category": ("컴퓨터공학과", 3, ["장학"], []),
        "wrong-grade": ("컴퓨터공학과", 2, ["장학"], []),
        "other-major": ("소프트웨어학과", 3, ["장학"], []),
        "both": ("컴퓨터공학과", 3, ["장학"], ["ai", "장학금"]),
        "keywords": ("컴퓨터공학과", 3, [], ["AI"]),
        "empty": ("컴퓨터공학과", 3, [], []),
        "unknown-year": ("컴퓨터공학과", None, ["장학"], []),
        "override": ("소프트웨어공학과", 2, [], []),
        "all-targets": ("경영학과", 1, ["장학"], []),
        "saved-terms": ("컴퓨터공학과", 3, ["장학"], ["다른 키워드"]),
    }
    filters = {
        "override": {"departments": ["컴퓨터공학과"], "grades": [3], "without_keywords": True},
        "all-targets": {"departments": [], "grades": [], "without_keywords": False},
        "saved-terms": {"departments": None, "grades": None, "without_keywords": True},
    }
    default_filter = {"departments": None, "grades": None, "without_keywords": False}
    students = {name: uuid4().hex[:20] for name in cases}
    subscriptions = {name: uuid4() for name in cases}
    try:
        with psycopg.connect(url) as conn:
            for name, (major, year, _, _) in cases.items():
                conn.execute("INSERT INTO users(student_id, major, year) VALUES (%s, %s, %s)", (students[name], major, year))
            major_source = conn.execute(
                "INSERT INTO source(code, name, kind, department) VALUES ('push-test', '학과', 'notice', '컴퓨터공학과') RETURNING source_id",
            ).fetchone()[0]
        for name, (_, _, categories, keywords) in cases.items():
            student = students[name]
            assert interest_settings.put_interest_settings(student, 0, keywords, categories, filters.get(name)) == {
                "revision": 1, "keywords": keywords, "categories": categories, "alert_filter": filters.get(name, default_filter),
            }
            assert notice_push.register(student, subscriptions[name], uuid4().hex, "all", [])

        # An older client can still change its keywords without clearing selected categories.
        saved = interest_settings.put_interest_settings(students["category"], 1, [])
        assert saved["categories"] == ["장학"]
        assert interest_settings.get_interest_settings(students["category"]) == saved
        saved_override = interest_settings.put_interest_settings(students["override"], 1, [])
        assert saved_override["alert_filter"] == filters["override"]

        with psycopg.connect(url) as conn:
            def publish(key, source, category, body, targets=()):
                notice_id = conn.execute(
                    """INSERT INTO content(source_id, url, title, content, body_content, category_id)
                       SELECT %s, %s, %s, %s, %s, category_id FROM category WHERE name = %s
                       RETURNING content_id""", (source, prefix + key, key, body, body, category),
                ).fetchone()[0]
                for kind, value in targets:
                    conn.execute(
                        "INSERT INTO notice_target(notice_id, kind, value, source_text) VALUES (%s, %s, %s, %s)",
                        (notice_id, kind, value, value),
                    )

            publish("major-grade", major_source, "장학", "AI 장학금", [("grade", "3학년")])
            publish("other-category", major_source, "수강", "AI")
            publish("common", common_source, "장학", "등록 안내")
            publish("targeted-common", common_source, "장학", "등록 안내", [("department", "소프트웨어공학과")])

        assert notice_push.match_events() == 4
        assert notice_push.match_events() == 0
        with psycopg.connect(url) as conn:
            deliveries = conn.execute(
                "SELECT notice_url, subscription_id FROM notice_push_delivery WHERE notice_url LIKE %s",
                (prefix + "%",),
            ).fetchall()
        expected = {
            "major-grade": ["category", "both", "keywords", "override", "all-targets", "saved-terms"],
            "other-category": ["keywords", "override"],
            "common": ["category", "wrong-grade", "other-major", "unknown-year", "override", "all-targets", "saved-terms"],
            "targeted-common": ["other-major", "all-targets"],
        }
        assert sorted(deliveries) == sorted(
            (prefix + key, subscriptions[name]) for key, names in expected.items() for name in names
        )
        reset = interest_settings.put_interest_settings(students["override"], 2, [], [], default_filter)
        assert reset["alert_filter"] == default_filter
    finally:
        with psycopg.connect(url) as conn:
            conn.execute("DELETE FROM users WHERE student_id = ANY(%s)", (list(students.values()),))
            conn.execute("DELETE FROM notice_push_event WHERE notice_url LIKE %s", (prefix + "%",))
