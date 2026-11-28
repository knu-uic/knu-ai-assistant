ALTER TABLE client_interest_settings
    DROP CONSTRAINT client_interest_settings_keywords_check,
    ADD CONSTRAINT client_interest_settings_keywords_check CHECK (cardinality(keywords) <= 15);
