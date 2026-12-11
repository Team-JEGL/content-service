ALTER TABLE content
    ADD COLUMN tags TEXT[] NOT NULL DEFAULT '{}',
    ADD CHECK (cardinality(tags) <= 20);

CREATE INDEX content_tags_idx ON content USING GIN (tags);
CREATE INDEX content_public_search_idx ON content (created_at DESC, id)
    WHERE review_status = 'APPROVED' AND visibility = 'PUBLIC';
