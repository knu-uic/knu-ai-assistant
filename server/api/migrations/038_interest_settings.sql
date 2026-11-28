ALTER TABLE users ADD COLUMN preference_account_id UUID NOT NULL DEFAULT gen_random_uuid() UNIQUE;

CREATE TABLE client_interest_settings (
    account_id UUID PRIMARY KEY REFERENCES users(preference_account_id) ON DELETE CASCADE,
    revision BIGINT NOT NULL CHECK (revision > 0),
    keywords TEXT[] NOT NULL CHECK (cardinality(keywords) <= 6)
);

INSERT INTO client_interest_settings (account_id, revision, keywords)
SELECT preference_account_id, 1, ARRAY(
    SELECT keyword
    FROM (
        SELECT DISTINCT ON (lower(keyword)) keyword, position
        FROM unnest(regexp_split_to_array(interests, ',')) WITH ORDINALITY AS value(raw, position)
        CROSS JOIN LATERAL (SELECT btrim(regexp_replace(raw, '[[:space:]]+', ' ', 'g')) AS keyword) AS cleaned
        WHERE char_length(keyword) BETWEEN 1 AND 40
        ORDER BY lower(keyword), position
    ) AS unique_keywords
    ORDER BY position
    LIMIT 6
)
FROM users WHERE btrim(interests) <> '';

ALTER TABLE users DROP COLUMN interests;
