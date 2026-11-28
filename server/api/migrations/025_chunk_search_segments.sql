-- One original source chunk can have several independently indexed search views.
DO $$ BEGIN
IF to_regclass('content_chunk') IS NOT NULL THEN
    ALTER TABLE content_chunk ALTER COLUMN embedding DROP NOT NULL;
    CREATE TABLE IF NOT EXISTS content_chunk_search (
        search_id BIGSERIAL PRIMARY KEY,
        parent_chunk_id BIGINT NOT NULL REFERENCES content_chunk(chunk_id) ON DELETE CASCADE,
        embedding_dataset_id BIGINT NOT NULL REFERENCES embedding_dataset(embedding_dataset_id) ON DELETE CASCADE,
        segment_idx INT NOT NULL,
        content TEXT NOT NULL,
        embedding_text TEXT NOT NULL,
        provenance JSONB NOT NULL DEFAULT '{}'::jsonb,
        embedding vector,
        error TEXT,
        UNIQUE(parent_chunk_id, segment_idx)
    );
    CREATE INDEX IF NOT EXISTS idx_content_chunk_search_keyword ON content_chunk_search USING gin (embedding_text gin_trgm_ops);
    CREATE INDEX IF NOT EXISTS idx_content_chunk_search_parent ON content_chunk_search(parent_chunk_id);
    CREATE INDEX IF NOT EXISTS idx_content_chunk_search_dataset ON content_chunk_search(embedding_dataset_id);
    EXECUTE $view$
    CREATE OR REPLACE VIEW content_chunk_search_view AS
    SELECT p.chunk_id,p.content_id,p.chunk_idx,p.content,p.chunk_type,p.attachment_name,
           p.source_asset_id,p.provenance,p.embedding,p.embedding_provider,p.embedding_model,
           p.embedding_dimension,p.embedding_dataset_id,p.created_at,p.content AS embedding_text
    FROM content_chunk p WHERE NOT EXISTS (
        SELECT 1 FROM content_chunk_search s WHERE s.parent_chunk_id=p.chunk_id)
    UNION ALL
    SELECT p.chunk_id,p.content_id,p.chunk_idx,s.content,p.chunk_type,p.attachment_name,
           p.source_asset_id,p.provenance || s.provenance || jsonb_build_object('parent_chunk_id',p.chunk_id),
           s.embedding,p.embedding_provider,p.embedding_model,p.embedding_dimension,
           p.embedding_dataset_id,p.created_at,s.embedding_text
    FROM content_chunk p JOIN content_chunk_search s ON s.parent_chunk_id=p.chunk_id
    $view$;
END IF;
END $$;
