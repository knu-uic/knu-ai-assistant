-- Binary payloads are separate from frequently searched metadata.
CREATE TABLE content_asset_blob (
    asset_id BIGINT PRIMARY KEY REFERENCES content_asset(asset_id) ON DELETE CASCADE,
    data BYTEA NOT NULL,
    sha256 CHAR(64) NOT NULL,
    size_bytes BIGINT NOT NULL CHECK (size_bytes = octet_length(data))
);

-- Rejected documents and unfinished crawls must survive a DB-only backup too.
CREATE TABLE extraction_review_asset (
    review_id BIGINT NOT NULL REFERENCES extraction_review(id) ON DELETE CASCADE,
    order_idx INT NOT NULL,
    metadata JSONB NOT NULL,
    data BYTEA,
    sha256 CHAR(64),
    size_bytes BIGINT,
    PRIMARY KEY (review_id, order_idx),
    CHECK (data IS NULL OR size_bytes = octet_length(data))
);
CREATE TABLE crawl_asset_blob (
    url VARCHAR(800) NOT NULL REFERENCES crawl_url_state(url) ON DELETE CASCADE,
    original_path TEXT NOT NULL,
    data BYTEA NOT NULL,
    sha256 CHAR(64) NOT NULL,
    size_bytes BIGINT NOT NULL CHECK (size_bytes = octet_length(data)),
    PRIMARY KEY (url, original_path)
);
