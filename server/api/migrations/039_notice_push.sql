CREATE TABLE notice_push_subscription (
    subscription_id UUID PRIMARY KEY,
    account_id UUID NOT NULL REFERENCES users(preference_account_id) ON DELETE CASCADE,
    token TEXT NOT NULL UNIQUE,
    notice_scope TEXT NOT NULL CHECK (notice_scope IN ('all', 'common', 'department')),
    departments TEXT[] NOT NULL,
    started_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX notice_push_subscription_account ON notice_push_subscription (account_id);

CREATE TABLE notice_push_event (
    notice_url TEXT PRIMARY KEY,
    content_id BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    matched_at TIMESTAMPTZ
);
CREATE INDEX notice_push_event_pending ON notice_push_event (created_at) WHERE matched_at IS NULL;

CREATE TABLE notice_push_delivery (
    notice_url TEXT NOT NULL REFERENCES notice_push_event ON DELETE CASCADE,
    subscription_id UUID NOT NULL REFERENCES notice_push_subscription ON DELETE CASCADE,
    next_attempt TIMESTAMPTZ NOT NULL DEFAULT now(),
    attempts INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (notice_url, subscription_id)
);
CREATE INDEX notice_push_delivery_pending ON notice_push_delivery (next_attempt);

-- Existing documents and later re-collections of these URLs must not send alerts.
INSERT INTO notice_push_event (notice_url, content_id, matched_at)
SELECT url, content_id, now() FROM content WHERE content_type = 'notice';

CREATE FUNCTION enqueue_notice_push() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO notice_push_event (notice_url, content_id, matched_at)
    VALUES (NEW.url, NEW.content_id,
            CASE WHEN EXISTS (SELECT 1 FROM notice_push_subscription) THEN NULL ELSE clock_timestamp() END)
    ON CONFLICT (notice_url) DO NOTHING;
    RETURN NEW;
END;
$$;

CREATE TRIGGER notice_push_after_insert AFTER INSERT ON content
FOR EACH ROW WHEN (NEW.content_type = 'notice' AND NEW.archived_at IS NULL)
EXECUTE FUNCTION enqueue_notice_push();
