CREATE INDEX IF NOT EXISTS idx_content_keyword_body ON content USING gin (body_content gin_trgm_ops);
CREATE INDEX IF NOT EXISTS idx_asset_keyword_text ON content_asset USING gin (extracted_text gin_trgm_ops)
    WHERE kind LIKE 'attachment_%';
