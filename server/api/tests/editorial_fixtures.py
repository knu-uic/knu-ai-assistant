"""Explicit pre-approved fixtures for tests of range selection, not approval itself.

The approval workflow is covered separately in test_editorial_database.py.
"""
def approve_curriculum_fixtures(conn):
    conn.execute("""INSERT INTO content_editorial(content_id,version,status,original,draft,published_version,published_at)
        SELECT content_id,1,'published',jsonb_build_object('original_content',content),
            jsonb_build_object('body_html',content),1,now() FROM content
        WHERE extra->>'retrieval_mode'='curriculum_sql'
        ON CONFLICT(content_id) DO NOTHING""")
