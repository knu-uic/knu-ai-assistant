-- Preserve the latest known deadline in the highest-priority group.
LOCK TABLE notice_period IN SHARE ROW EXCLUSIVE MODE;

WITH ranked AS (
    SELECT period_id, row_number() OVER (
        PARTITION BY notice_id
        ORDER BY CASE
            WHEN kind IN ('application', 'document_submission', 'registration') THEN 0
            WHEN kind = 'event' THEN 1
            WHEN kind = 'payment' THEN 2
            WHEN kind = 'result_announcement' THEN 3
            ELSE 4
        END,
        (CASE WHEN kind = 'result_announcement' THEN COALESCE(ends_on, starts_on)
              ELSE ends_on END) DESC NULLS LAST,
        starts_on DESC NULLS LAST, order_idx, period_id
    ) AS rank
    FROM notice_period
)
DELETE FROM notice_period p USING ranked
WHERE p.period_id = ranked.period_id AND ranked.rank > 1;

ALTER TABLE notice_period ADD CONSTRAINT notice_period_one_per_notice UNIQUE (notice_id);
DROP INDEX IF EXISTS idx_notice_period_notice;
