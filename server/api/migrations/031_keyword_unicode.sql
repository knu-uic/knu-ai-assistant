-- Normalize comparison/index keys only. Stored source and returned excerpts
-- retain original characters, including Roman numerals and full-width forms.
CREATE OR REPLACE FUNCTION knu_keyword_excerpt(source_text text, raw_pattern text, term text)
RETURNS text LANGUAGE plpgsql IMMUTABLE STRICT PARALLEL SAFE AS $$
DECLARE
    excerpt text;
    folded text;
    hit integer;
    lo integer;
    hi integer;
    mid integer;
    source_start integer;
    source_end integer;
BEGIN
    excerpt := substring(source_text FROM raw_pattern);
    IF excerpt IS NOT NULL THEN RETURN excerpt; END IF;
    folded := normalize(source_text, NFKC);
    hit := strpos(lower(folded), lower(term));
    IF hit = 0 THEN RETURN NULL; END IF;
    -- Map a normalized match back to original character offsets by finding
    -- the shortest original prefixes covering its start/end. This handles
    -- expansions (e.g. Ⅷ -> VIII) and combining characters without guessing.
    lo := 1; hi := char_length(source_text);
    WHILE lo < hi LOOP
        mid := (lo + hi) / 2;
        IF char_length(normalize(left(source_text, mid), NFKC)) >= hit THEN hi := mid;
        ELSE lo := mid + 1; END IF;
    END LOOP;
    source_start := lo;
    lo := source_start; hi := char_length(source_text);
    WHILE lo < hi LOOP
        mid := (lo + hi) / 2;
        IF char_length(normalize(left(source_text, mid), NFKC)) > hit + char_length(term) - 1 THEN hi := mid;
        ELSE lo := mid + 1; END IF;
    END LOOP;
    source_end := CASE WHEN char_length(normalize(left(source_text, lo), NFKC)) > hit + char_length(term) - 1
        THEN greatest(source_start, lo - 1) ELSE lo END;
    RETURN substring(source_text FROM greatest(1, source_start - 100)
        FOR source_end - greatest(1, source_start - 100) + 1 + 160);
END $$;

CREATE INDEX IF NOT EXISTS idx_content_title_nfkc ON content USING gin ((normalize(title, NFKC)) gin_trgm_ops);
CREATE INDEX IF NOT EXISTS idx_content_body_nfkc ON content USING gin ((normalize(body_content, NFKC)) gin_trgm_ops);
CREATE INDEX IF NOT EXISTS idx_content_text_nfkc ON content USING gin ((normalize(content, NFKC)) gin_trgm_ops);
CREATE INDEX IF NOT EXISTS idx_asset_text_nfkc ON content_asset USING gin ((normalize(extracted_text, NFKC)) gin_trgm_ops)
    WHERE kind LIKE 'attachment_%';
DO $$ BEGIN
    IF to_regclass('content_chunk') IS NOT NULL THEN
        CREATE INDEX IF NOT EXISTS idx_chunk_keyword_nfkc ON content_chunk USING gin
            ((normalize(substring(content FROM COALESCE((provenance->>'content_offset')::integer,0)+1), NFKC)) gin_trgm_ops);
    END IF;
    IF to_regclass('content_chunk_search') IS NOT NULL THEN
        CREATE INDEX IF NOT EXISTS idx_segment_keyword_nfkc ON content_chunk_search USING gin ((normalize(embedding_text, NFKC)) gin_trgm_ops);
    END IF;
END $$;
