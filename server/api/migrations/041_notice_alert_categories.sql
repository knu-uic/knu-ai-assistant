ALTER TABLE client_interest_settings
    ADD COLUMN categories TEXT[] NOT NULL DEFAULT '{}',
    ADD CONSTRAINT client_interest_settings_categories_check CHECK (
        cardinality(categories) <= 5
        AND categories <@ ARRAY['장학', '수강', '취업(진로)', '행사(공모전)', '일반(기타)']
    );
