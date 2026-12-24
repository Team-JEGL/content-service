SET LOCAL lock_timeout = '5s';

-- DL-CT02 (Duet-D17, D-V41-67): Webtoon and webnovel user request workflow.
-- Seed webtoon and webnovel categories as data (idempotent).
INSERT INTO category (id, category_key, parent_key, names, active, created_at, updated_at)
SELECT seed.id::uuid, seed.category_key, NULL, seed.names::jsonb, TRUE, now(), now()
FROM (
    VALUES
        ('019ad6c0-0000-7000-8000-00000000000d', 'webtoon', '{"ko-KR": "웹툰", "en-US": "Webtoon"}'),
        ('019ad6c0-0000-7000-8000-00000000000e', 'webnovel', '{"ko-KR": "웹소설", "en-US": "Webnovel"}')
) AS seed (id, category_key, names)
ON CONFLICT (category_key) DO NOTHING;

-- Verification workflow tracking for user-submitted webtoon/webnovel requests.
-- Starts in ADMIN_ONLY mode while AI primary pre-check remains OFF.
CREATE TABLE content_verification_workflow (
    content_id UUID PRIMARY KEY REFERENCES content (id) ON DELETE CASCADE,
    workflow_type TEXT NOT NULL CHECK (workflow_type IN ('WEB_FICTION_REQUEST')),
    verification_mode TEXT NOT NULL CHECK (verification_mode IN ('ADMIN_ONLY', 'AI_PRIMARY_THEN_ADMIN')),
    stage TEXT NOT NULL CHECK (
        stage IN (
            'AWAITING_ADMIN_REVIEW',
            'AI_PRECHECK_COMPLETED',
            'ADMIN_APPROVED',
            'ADMIN_REJECTED'
        )
    ),
    ai_precheck_status TEXT NOT NULL CHECK (
        ai_precheck_status IN ('DISABLED', 'PASSED', 'FLAGGED', 'FAILED')
    ),
    ai_precheck_summary TEXT CHECK (char_length(ai_precheck_summary) <= 500),
    ai_prechecked_at TIMESTAMPTZ,
    decided_by_type TEXT CHECK (decided_by_type IN ('USER', 'GROUP', 'SYSTEM')),
    decided_by_id UUID,
    decided_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (updated_at >= created_at)
);

CREATE INDEX content_verification_workflow_stage_idx
    ON content_verification_workflow (stage, created_at, content_id);
