-- Individual saves recorded readiness and last_synced_at but omitted
-- completed_at. Recover only a completed, internally consistent nonempty
-- dataset. Never turn stale, failed, building or uninitialised rows into ready.
DO $$
BEGIN
IF to_regclass('content_chunk') IS NULL OR to_regclass('content_chunk_search') IS NULL THEN
    RETURN; -- A fresh installation creates the chunk tables after migrations.
END IF;
UPDATE embedding_dataset d
SET completed_at=d.last_synced_at
WHERE d.status='ready' AND d.completed_at IS NULL
  AND d.last_synced_at IS NOT NULL AND d.error IS NULL
  AND d.total_chunks>0 AND d.completed_notices=d.total_notices
  AND d.total_chunks=(SELECT count(*) FROM content_chunk c
                     WHERE c.embedding_dataset_id=d.embedding_dataset_id)
  AND d.completed_notices=(SELECT count(DISTINCT c.content_id) FROM content_chunk c
                           WHERE c.embedding_dataset_id=d.embedding_dataset_id)
  AND NOT EXISTS (SELECT 1 FROM content_chunk c
                  WHERE c.embedding_dataset_id=d.embedding_dataset_id AND c.embedding IS NULL)
  AND NOT EXISTS (SELECT 1 FROM content_chunk_search s
                  WHERE s.embedding_dataset_id=d.embedding_dataset_id
                    AND (s.error IS NOT NULL OR s.embedding IS NULL));
END $$;
