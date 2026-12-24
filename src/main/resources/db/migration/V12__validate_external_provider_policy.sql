SET LOCAL lock_timeout = '5s';

-- Validate the non-storable provider CHECK under ShareUpdateExclusiveLock
-- so concurrent reads and writes continue without blocking.
ALTER TABLE content_external_id
    VALIDATE CONSTRAINT content_external_id_storable_provider_chk;
