CREATE EXTENSION IF NOT EXISTS pg_trgm;
CREATE INDEX IF NOT EXISTS idx_content_keyword_title ON content USING gin (title gin_trgm_ops);
CREATE INDEX IF NOT EXISTS idx_content_keyword_summary ON content USING gin (summary gin_trgm_ops);
CREATE INDEX IF NOT EXISTS idx_content_keyword_text ON content USING gin (content gin_trgm_ops);

-- Fresh installations create content_chunk in init_db after migrations.
DO $$ BEGIN
    IF to_regclass('content_chunk') IS NOT NULL THEN
        CREATE INDEX IF NOT EXISTS idx_content_chunk_keyword ON content_chunk USING gin
            ((substring(content FROM COALESCE((provenance->>'content_offset')::integer,0)+1)) gin_trgm_ops);
    END IF;
END $$;
