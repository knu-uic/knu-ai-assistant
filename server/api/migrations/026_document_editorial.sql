-- Extracted source and original blobs remain separate from administrator revisions.
CREATE TABLE IF NOT EXISTS content_editorial (
    content_id bigint PRIMARY KEY REFERENCES content(content_id) ON DELETE CASCADE,
    version integer NOT NULL DEFAULT 0,
    status text NOT NULL DEFAULT 'draft' CHECK (status IN ('draft','published')),
    original jsonb NOT NULL,
    draft jsonb NOT NULL,
    published_version integer,
    updated_at timestamptz NOT NULL DEFAULT now(),
    published_at timestamptz
);
CREATE TABLE IF NOT EXISTS content_editorial_revision (
    revision_id bigserial PRIMARY KEY,
    content_id bigint NOT NULL REFERENCES content(content_id) ON DELETE CASCADE,
    version integer NOT NULL,
    action text NOT NULL CHECK (action IN ('save','publish','revoke')),
    payload jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
-- Missing approval fails closed, including curricula crawled before this migration.
CREATE OR REPLACE VIEW published_content AS
SELECT n.* FROM content n
WHERE COALESCE(n.extra->>'retrieval_mode','') <> 'curriculum_sql'
   OR EXISTS (SELECT 1 FROM content_editorial e
              WHERE e.content_id=n.content_id AND e.published_version IS NOT NULL);
-- One PDF blob can belong to page 1 while an approved curriculum is page 5.
-- Original public bytes may be opened from an approved page; this does not
-- publish the unapproved normalized text of its sibling pages.
CREATE OR REPLACE VIEW published_attachment_asset AS
SELECT a.* FROM content_asset a JOIN content n USING(content_id)
WHERE EXISTS (SELECT 1 FROM published_content p WHERE p.content_id=n.content_id)
 OR (a.kind='attachment_pdf' AND EXISTS (
    SELECT 1 FROM published_content p JOIN content_asset_blob b ON b.asset_id=a.asset_id
    WHERE p.source_id=n.source_id AND p.extra->>'retrieval_mode'='curriculum_sql'
      AND p.extra->>'source_pdf_url'=a.source_url AND p.extra->>'source_sha256'=b.sha256));
