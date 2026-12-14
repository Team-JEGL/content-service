ALTER TABLE content_user_review
    ADD COLUMN visibility TEXT NOT NULL DEFAULT 'PUBLIC'
        CHECK (visibility IN ('PUBLIC', 'FOLLOWERS', 'PRIVATE')),
    ADD COLUMN hidden_at TIMESTAMPTZ;
