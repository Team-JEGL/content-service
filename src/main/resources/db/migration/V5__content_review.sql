-- Store the first successful review response in the decision transaction, independently of registration keys.
CREATE TABLE content_review_key (
    principal_id UUID NOT NULL,
    idempotency_key UUID NOT NULL,
    request_hash TEXT NOT NULL,
    content_id UUID NOT NULL REFERENCES content (id) DEFERRABLE INITIALLY DEFERRED,
    decided JSONB,
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (principal_id, idempotency_key)
);

CREATE INDEX content_review_queue_idx ON content (review_status, created_at, id);
