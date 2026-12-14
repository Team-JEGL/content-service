-- E4-01 likes and reviews (content.preference.events).
-- A (content, user) pair has one like row for good: removing a like keeps the row inactive, so the like id and
-- its version survive and a later like continues the version (E1-D09 v2).
CREATE TABLE content_like (
    like_id UUID PRIMARY KEY,
    content_id UUID NOT NULL REFERENCES content (id),
    user_id UUID NOT NULL,
    active BOOLEAN NOT NULL,
    version INTEGER NOT NULL CHECK (version >= 1),
    changed_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT content_like_pair UNIQUE (content_id, user_id)
);

CREATE INDEX content_like_active_idx ON content_like (content_id) WHERE active;

-- A user has at most one live review per content item. Deleted reviews keep their row and last version.
CREATE TABLE content_user_review (
    id UUID PRIMARY KEY,
    content_id UUID NOT NULL REFERENCES content (id),
    author_id UUID NOT NULL,
    body TEXT NOT NULL,
    version INTEGER NOT NULL CHECK (version >= 1),
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    deleted_at TIMESTAMPTZ,
    CONSTRAINT content_user_review_times CHECK (updated_at >= created_at),
    CONSTRAINT content_user_review_deleted CHECK (deleted_at IS NULL OR deleted_at = updated_at)
);

CREATE UNIQUE INDEX content_user_review_live_author_idx
    ON content_user_review (content_id, author_id)
    WHERE deleted_at IS NULL;

CREATE INDEX content_user_review_list_idx
    ON content_user_review (content_id, created_at DESC, id DESC)
    WHERE deleted_at IS NULL;
