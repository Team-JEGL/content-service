-- Catalog items (E1-04). The category is referenced by its immutable key; tags and external ids are later units.
CREATE TABLE content (
    id UUID PRIMARY KEY,
    category_key TEXT NOT NULL REFERENCES category (category_key),
    title TEXT NOT NULL CHECK (char_length(title) BETWEEN 1 AND 200),
    original_title TEXT CHECK (char_length(original_title) <= 200),
    description TEXT CHECK (char_length(description) <= 5000),
    parent_id UUID REFERENCES content (id),
    release_date DATE,
    attributes JSONB NOT NULL CHECK (jsonb_typeof(attributes) = 'object'),
    visibility TEXT NOT NULL CHECK (visibility IN ('PUBLIC', 'PRIVATE')),
    review_status TEXT NOT NULL CHECK (review_status IN ('PENDING', 'APPROVED', 'REJECTED')),
    registered_by_type TEXT NOT NULL CHECK (registered_by_type IN ('USER', 'GROUP', 'SYSTEM')),
    registered_by_id UUID NOT NULL,
    version INTEGER NOT NULL CHECK (version >= 1),
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (parent_id IS NULL OR parent_id <> id),
    CHECK (updated_at >= created_at)
);

CREATE INDEX content_parent_idx ON content (parent_id) WHERE parent_id IS NOT NULL;
CREATE INDEX content_category_idx ON content (category_key);
CREATE INDEX content_registrant_idx ON content (registered_by_id, created_at);

-- Idempotency-Key of POST /api/v1/contents, scoped to the calling principal. The row is claimed in the registration
-- transaction, so a concurrent retry with the same key waits for the first attempt and then replays its result.
-- `registered` is the content row as first registered (to_jsonb), so a retry reproduces the first 201 response.
CREATE TABLE content_registration_key (
    principal_id UUID NOT NULL,
    idempotency_key UUID NOT NULL,
    request_hash TEXT NOT NULL,
    content_id UUID NOT NULL REFERENCES content (id) DEFERRABLE INITIALLY DEFERRED,
    registered JSONB,
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (principal_id, idempotency_key)
);
