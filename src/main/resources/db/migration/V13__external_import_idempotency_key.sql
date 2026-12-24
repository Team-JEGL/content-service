SET LOCAL lock_timeout = '5s';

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

CREATE INDEX content_external_import_key_content_idx
    ON content_external_import_key (content_id);
