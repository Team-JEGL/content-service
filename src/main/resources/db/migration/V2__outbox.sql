-- Transactional outbox for content.* topics. Rows are written in the business transaction and
-- relayed in sequence order; published_at is set only after the broker acknowledged the record.
CREATE TABLE outbox_event (
    id UUID PRIMARY KEY,
    sequence_number BIGINT GENERATED ALWAYS AS IDENTITY,
    topic TEXT NOT NULL,
    partition_key TEXT NOT NULL,
    payload TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    published_at TIMESTAMPTZ
);

CREATE INDEX outbox_event_pending_idx ON outbox_event (sequence_number) WHERE published_at IS NULL;
