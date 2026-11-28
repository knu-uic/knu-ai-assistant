-- Curriculum is indexed by source department and intake range, never notice audiences.
UPDATE content SET summary=NULL,extra=extra-'notice_audience',updated_at=now()
WHERE extra->>'retrieval_mode'='curriculum_sql';
DELETE FROM notice_target WHERE notice_id IN (SELECT content_id FROM content WHERE extra->>'retrieval_mode'='curriculum_sql');
DELETE FROM notice_period WHERE notice_id IN (SELECT content_id FROM content WHERE extra->>'retrieval_mode'='curriculum_sql');
-- Current drafts follow the new contract; original snapshots and revision history stay intact.
UPDATE content_editorial e SET draft=(e.draft-'notice_metadata')||'{"summary":""}'::jsonb,updated_at=now()
FROM content n WHERE e.content_id=n.content_id AND n.extra->>'retrieval_mode'='curriculum_sql';
