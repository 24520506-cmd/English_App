CREATE TABLE learning_attempt (
    attempt_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES app_user(user_id) ON DELETE CASCADE,
    content_id UUID NOT NULL REFERENCES lesson_content(content_id) ON DELETE RESTRICT,
    lesson_version INTEGER NOT NULL,
    lesson_snapshot JSONB NOT NULL,
    current_step VARCHAR(20) NOT NULL DEFAULT 'vocabulary'
        CHECK (current_step IN ('vocabulary','listening','writing','completed')),
    status VARCHAR(20) NOT NULL DEFAULT 'in_progress'
        CHECK (status IN ('in_progress','completed')),
    started_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at TIMESTAMPTZ
);
CREATE INDEX idx_learning_attempt_user_recent ON learning_attempt(user_id, started_at DESC);
CREATE UNIQUE INDEX idx_learning_attempt_one_open ON learning_attempt(user_id, content_id)
    WHERE status = 'in_progress';

CREATE TABLE learning_vocabulary_progress (
    attempt_id UUID NOT NULL REFERENCES learning_attempt(attempt_id) ON DELETE CASCADE,
    item_id VARCHAR(120) NOT NULL,
    seen_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (attempt_id, item_id)
);

CREATE TABLE learning_audio_completion (
    attempt_id UUID PRIMARY KEY REFERENCES learning_attempt(attempt_id) ON DELETE CASCADE,
    audio_asset_id VARCHAR(120) NOT NULL,
    reported_played_ms BIGINT NOT NULL CHECK (reported_played_ms >= 0),
    confirmed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE learning_answer_draft (
    attempt_id UUID NOT NULL REFERENCES learning_attempt(attempt_id) ON DELETE CASCADE,
    activity_kind VARCHAR(20) NOT NULL CHECK (activity_kind IN ('listening','writing')),
    item_id VARCHAR(120) NOT NULL,
    answer JSONB NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (attempt_id, activity_kind, item_id)
);

CREATE TABLE learning_submission (
    submission_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    attempt_id UUID NOT NULL REFERENCES learning_attempt(attempt_id) ON DELETE CASCADE,
    kind VARCHAR(20) NOT NULL CHECK (kind IN ('listening','writing')),
    idempotency_key UUID NOT NULL,
    body_sha256 CHAR(64) NOT NULL,
    request_body JSONB NOT NULL,
    response_body JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (attempt_id, kind, idempotency_key)
);
CREATE INDEX idx_learning_submission_attempt ON learning_submission(attempt_id, created_at);
