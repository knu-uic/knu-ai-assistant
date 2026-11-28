-- Durable work, independent of a crawl HTTP request or Redis retention.
CREATE TABLE document_analysis_job (
    job_id UUID PRIMARY KEY,
    identity CHAR(64) NOT NULL UNIQUE,
    notice_url VARCHAR(800) NOT NULL REFERENCES crawl_url_state(url) ON DELETE CASCADE,
    filename TEXT NOT NULL,
    source_url TEXT NOT NULL,
    source_sha256 CHAR(64) NOT NULL,
    source_data BYTEA NOT NULL,
    analysis_identity CHAR(64) NOT NULL,
    state TEXT NOT NULL DEFAULT 'queued' CHECK (state IN ('queued','processing','paused','failed','complete')),
    phase TEXT NOT NULL CHECK (phase IN ('render','pages','assemble','complete')),
    view_data BYTEA,
    render_info JSONB,
    unit_count INT,
    next_unit INT NOT NULL DEFAULT 1 CHECK (next_unit >= 1),
    figure_count INT NOT NULL DEFAULT 0,
    failure_attempts INT NOT NULL DEFAULT 0,
    last_error TEXT,
    lease_token UUID,
    lease_until TIMESTAMPTZ,
    result JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE document_analysis_page (
    job_id UUID NOT NULL REFERENCES document_analysis_job(job_id) ON DELETE CASCADE,
    unit_number INT NOT NULL CHECK (unit_number >= 1),
    result JSONB NOT NULL,
    elapsed_seconds DOUBLE PRECISION NOT NULL,
    PRIMARY KEY (job_id, unit_number)
);
CREATE INDEX document_analysis_dispatch ON document_analysis_job(state, updated_at);
