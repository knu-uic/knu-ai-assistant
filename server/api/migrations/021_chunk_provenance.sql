-- Fresh installations create content_chunk in init_db after migrations.
DO $$ BEGIN
    IF to_regclass('content_chunk') IS NOT NULL THEN
        ALTER TABLE content_chunk
            ADD COLUMN source_asset_id BIGINT REFERENCES content_asset(asset_id) ON DELETE SET NULL,
            ADD COLUMN provenance JSONB NOT NULL DEFAULT '{}'::jsonb;
        CREATE INDEX idx_content_chunk_source_asset ON content_chunk(source_asset_id);
    END IF;
END $$;
