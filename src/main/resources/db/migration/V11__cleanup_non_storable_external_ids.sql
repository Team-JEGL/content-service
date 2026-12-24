SET LOCAL lock_timeout = '5s';

-- D-V41-112 / Duet-D16 / Duet-D18:
-- Remove only legacy spotify/anilist external ID links while keeping all content rows intact.
-- Uses PK (provider, external_id) index scan and holds only RowExclusiveLock.
DELETE FROM content_external_id
WHERE provider IN ('spotify', 'anilist');
