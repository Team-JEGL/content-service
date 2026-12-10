-- Relay claims for outbox_event (E1-04 Catalog prerequisites).
-- A relay claims the oldest unpublished row of each partition key in one autocommit statement
-- (claim_token + claim_expires_at lease), sends it to Kafka without holding a transaction or row lock,
-- and completes the row only while its token still owns it. A failed row waits until next_attempt_at
-- (exponential backoff on attempts) and blocks only later rows of the same key; an expired lease lets
-- another relay claim the row again, which re-sends the same CloudEvent (at-least-once).
ALTER TABLE outbox_event
    ADD COLUMN attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    ADD COLUMN next_attempt_at TIMESTAMPTZ,
    ADD COLUMN claim_token UUID,
    ADD COLUMN claim_expires_at TIMESTAMPTZ,
    ADD CONSTRAINT outbox_event_claim_pair CHECK ((claim_token IS NULL) = (claim_expires_at IS NULL));

-- Serves the per-key "no earlier unpublished row" check of the claim.
CREATE INDEX outbox_event_partition_pending_idx
    ON outbox_event (partition_key, sequence_number)
    WHERE published_at IS NULL;
