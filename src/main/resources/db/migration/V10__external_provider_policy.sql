-- D-V41-112 / Duet-D16 / Duet-D18:
-- Spotify is excluded at launch and AniList is detail-only (never persisted).
ALTER TABLE content_external_id
    ADD CONSTRAINT content_external_id_storable_provider_chk
        CHECK (provider NOT IN ('spotify', 'anilist'));

-- Idempotency-Key storage for POST /api/v1/external-providers/{provider}/imports.
CREATE TABLE content_external_import_key (
    principal_id UUID NOT NULL,
    idempotency_key UUID NOT NULL,
    request_hash TEXT NOT NULL,
    content_id UUID NOT NULL REFERENCES content (id) DEFERRABLE INITIALLY DEFERRED,
    imported JSONB,
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (principal_id, idempotency_key)
);
