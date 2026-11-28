-- Private, resumable full-document review state. Source documents are unchanged.
CREATE TABLE IF NOT EXISTS document_review_task (
    review_id UUID PRIMARY KEY,
    principal TEXT NOT NULL,
    instruction TEXT NOT NULL,
    sources JSONB NOT NULL,
    source_index INTEGER NOT NULL DEFAULT 0 CHECK (source_index >= 0),
    next_block INTEGER NOT NULL DEFAULT 1 CHECK (next_block >= 1),
    sections_done INTEGER NOT NULL DEFAULT 0 CHECK (sections_done >= 0),
    status TEXT NOT NULL DEFAULT 'partial' CHECK (status IN
        ('partial','running','complete','blocked','source_changed','error')),
    lease_token UUID,
    lease_until TIMESTAMPTZ,
    last_error TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS document_review_owner ON document_review_task(principal, updated_at DESC);
CREATE TABLE IF NOT EXISTS document_review_section (
    review_id UUID NOT NULL REFERENCES document_review_task ON DELETE CASCADE,
    section_no INTEGER NOT NULL,
    content_id BIGINT NOT NULL,
    source_hash TEXT NOT NULL,
    block_start INTEGER NOT NULL,
    block_end INTEGER NOT NULL CHECK (block_end >= block_start),
    char_start INTEGER NOT NULL,
    char_end INTEGER NOT NULL CHECK (char_end >= char_start),
    findings JSONB NOT NULL,
    unresolved JSONB NOT NULL,
    calculations JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (review_id, section_no)
);
CREATE TABLE IF NOT EXISTS document_review_evidence (
    evidence_id UUID PRIMARY KEY,
    review_id UUID NOT NULL,
    section_no INTEGER NOT NULL,
    content_id BIGINT NOT NULL,
    source_hash TEXT NOT NULL,
    char_start INTEGER NOT NULL,
    char_end INTEGER NOT NULL CHECK (char_end > char_start),
    exact_quote TEXT NOT NULL,
    source_numbers JSONB NOT NULL DEFAULT '[]',
    FOREIGN KEY (review_id, section_no) REFERENCES document_review_section ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS document_review_evidence_task ON document_review_evidence(review_id, section_no);
