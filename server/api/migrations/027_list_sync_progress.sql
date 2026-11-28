CREATE TABLE IF NOT EXISTS notice_list_sync_state (
    singleton boolean PRIMARY KEY DEFAULT true CHECK(singleton),
    snapshot jsonb NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT now()
);
