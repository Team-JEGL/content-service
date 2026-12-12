CREATE TABLE content_external_id (
    provider text COLLATE "C" NOT NULL CHECK (provider ~ '^[a-z][a-z0-9-]{1,39}$'),
    external_id text COLLATE "C" NOT NULL CHECK (char_length(external_id) BETWEEN 1 AND 128),
    content_id uuid NOT NULL REFERENCES content(id) ON DELETE CASCADE,
    position integer NOT NULL CHECK (position BETWEEN 0 AND 9),
    PRIMARY KEY (provider, external_id)
);

CREATE INDEX content_external_id_content_idx ON content_external_id (content_id);
