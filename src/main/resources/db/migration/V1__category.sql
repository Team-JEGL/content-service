-- Categories are data: a new category is a row, never a code or contract change (E1-04).
CREATE TABLE category (
    id UUID PRIMARY KEY,
    category_key TEXT NOT NULL UNIQUE CHECK (category_key ~ '^[a-z][a-z0-9-]{1,39}$'),
    parent_key TEXT REFERENCES category (category_key),
    names JSONB NOT NULL CHECK (jsonb_typeof(names) = 'object' AND names <> '{}'::jsonb),
    active BOOLEAN NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (parent_key IS NULL OR parent_key <> category_key),
    CHECK (updated_at >= created_at)
);

CREATE INDEX category_parent_idx ON category (parent_key, category_key);

-- Initial data: the twelve content scopes of v3 §6.4. Ids are fixed UUID v7 values.
INSERT INTO category (id, category_key, parent_key, names, active, created_at, updated_at)
SELECT seed.id::uuid, seed.category_key, NULL, seed.names::jsonb, TRUE, now(), now()
FROM (
    VALUES
        ('019ad6c0-0000-7000-8000-000000000001', 'movie', '{"ko-KR": "영화", "en-US": "Movie"}'),
        ('019ad6c0-0000-7000-8000-000000000002', 'animation', '{"ko-KR": "애니메이션", "en-US": "Animation"}'),
        ('019ad6c0-0000-7000-8000-000000000003', 'series', '{"ko-KR": "시리즈", "en-US": "Series"}'),
        ('019ad6c0-0000-7000-8000-000000000004', 'music', '{"ko-KR": "음악", "en-US": "Music"}'),
        ('019ad6c0-0000-7000-8000-000000000005', 'game', '{"ko-KR": "게임", "en-US": "Game"}'),
        ('019ad6c0-0000-7000-8000-000000000006', 'book', '{"ko-KR": "도서", "en-US": "Book"}'),
        ('019ad6c0-0000-7000-8000-000000000007', 'sport', '{"ko-KR": "스포츠", "en-US": "Sport"}'),
        ('019ad6c0-0000-7000-8000-000000000008', 'exercise', '{"ko-KR": "운동", "en-US": "Exercise"}'),
        ('019ad6c0-0000-7000-8000-000000000009', 'education', '{"ko-KR": "교육", "en-US": "Education"}'),
        ('019ad6c0-0000-7000-8000-00000000000a', 'travel', '{"ko-KR": "여행", "en-US": "Travel"}'),
        ('019ad6c0-0000-7000-8000-00000000000b', 'experience', '{"ko-KR": "체험", "en-US": "Experience"}'),
        ('019ad6c0-0000-7000-8000-00000000000c', 'custom', '{"ko-KR": "사용자 정의", "en-US": "Custom"}')
) AS seed (id, category_key, names);
