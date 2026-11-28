ALTER TABLE client_interest_settings
    ADD COLUMN target_departments TEXT[],
    ADD COLUMN target_grades INTEGER[],
    ADD COLUMN without_keywords BOOLEAN NOT NULL DEFAULT false,
    ADD CONSTRAINT client_interest_settings_target_departments_check CHECK (cardinality(target_departments) <= 100),
    ADD CONSTRAINT client_interest_settings_target_grades_check CHECK (
        cardinality(target_grades) <= 4 AND target_grades <@ ARRAY[1, 2, 3, 4]
    );
