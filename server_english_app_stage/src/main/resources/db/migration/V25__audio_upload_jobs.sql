CREATE TABLE audio_upload_job (
    job_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    actor_id UUID NOT NULL REFERENCES app_user(user_id),
    content_id UUID NOT NULL REFERENCES lesson_content(content_id),
    asset_id VARCHAR(120) NOT NULL,
    staged_upload_id UUID NOT NULL,
    status VARCHAR(12) NOT NULL DEFAULT 'queued'
        CHECK (status IN ('queued','processing','succeeded','failed')),
    attempt_count SMALLINT NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    lease_until TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    started_at TIMESTAMPTZ,
    completed_at TIMESTAMPTZ,
    result JSONB,
    error_code VARCHAR(80)
);
CREATE INDEX idx_audio_upload_job_queue ON audio_upload_job(status,next_attempt_at,created_at);
