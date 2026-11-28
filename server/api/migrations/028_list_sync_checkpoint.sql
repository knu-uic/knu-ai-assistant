CREATE TABLE IF NOT EXISTS notice_list_sync_checkpoint (
    source_id bigint PRIMARY KEY REFERENCES source(source_id) ON DELETE CASCADE,
    successful_at timestamptz NOT NULL,
    signature text NOT NULL,
    pages_total integer NOT NULL
);
-- Existing pre-incremental runs genuinely read every page. Only sources with
-- explicit successful complete coverage are eligible for an initial checkpoint.
INSERT INTO notice_list_sync_checkpoint(source_id,successful_at,signature,pages_total)
SELECT s.source_id,COALESCE((j.snapshot->>'finished_at')::timestamptz,j.updated_at),'',
       (item->>'pages_total')::int
FROM notice_list_sync_state j CROSS JOIN LATERAL jsonb_array_elements(j.snapshot->'sources') item
JOIN source s ON s.code=item->>'code'
WHERE item->>'status'='complete' AND (item->>'pages_total')::int>0
  AND item->>'pages_completed'=item->>'pages_total'
ON CONFLICT(source_id) DO NOTHING;
