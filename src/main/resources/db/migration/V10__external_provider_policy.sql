SET LOCAL lock_timeout = '5s';

-- D-V41-112 / Duet-D16 / Duet-D18:
-- Spotify is excluded at launch and AniList is detail-only (never persisted).
-- Add CHECK as NOT VALID under a brief metadata lock so new writes are rejected immediately
-- without scanning existing rows. Legacy rows are cleaned in V11 and validated in V12.
ALTER TABLE content_external_id
    ADD CONSTRAINT content_external_id_storable_provider_chk
        CHECK (provider NOT IN ('spotify', 'anilist')) NOT VALID;
