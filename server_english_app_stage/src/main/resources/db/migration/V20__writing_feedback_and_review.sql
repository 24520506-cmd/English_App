ALTER TABLE learning_attempt ADD COLUMN audio_relative_path_snapshot TEXT;
UPDATE learning_attempt la SET audio_relative_path_snapshot=lc.audio_relative_path
FROM lesson_content lc WHERE lc.content_id=la.content_id;

CREATE TABLE writing_feedback_job (
    job_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    attempt_id UUID NOT NULL REFERENCES learning_attempt(attempt_id) ON DELETE CASCADE,
    job_kind VARCHAR(20) NOT NULL CHECK (job_kind IN ('initial','correction')),
    prompt_id VARCHAR(120),
    version SMALLINT NOT NULL CHECK (version IN (1,2)),
    generation SMALLINT NOT NULL DEFAULT 1 CHECK (generation >= 1),
    retry_of_job_id UUID UNIQUE REFERENCES writing_feedback_job(job_id) ON DELETE CASCADE,
    status VARCHAR(24) NOT NULL DEFAULT 'queued'
        CHECK (status IN ('queued','processing','ready','retryable_error','deferred_quota','failed')),
    request_body JSONB NOT NULL,
    response_body JSONB,
    provider_calls SMALLINT NOT NULL DEFAULT 0 CHECK (provider_calls BETWEEN 0 AND 3),
    retry_after_at TIMESTAMPTZ,
    last_error_code VARCHAR(64),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK ((job_kind='initial' AND prompt_id IS NULL AND version=1)
        OR (job_kind='correction' AND prompt_id IS NOT NULL AND version=2))
);
CREATE UNIQUE INDEX idx_feedback_initial_generation ON writing_feedback_job(attempt_id,generation) WHERE job_kind='initial';
CREATE UNIQUE INDEX idx_feedback_correction_generation ON writing_feedback_job(attempt_id,prompt_id,generation) WHERE job_kind='correction';
CREATE UNIQUE INDEX idx_feedback_initial_active ON writing_feedback_job(attempt_id)
    WHERE job_kind='initial' AND status IN ('queued','processing','retryable_error','deferred_quota');
CREATE UNIQUE INDEX idx_feedback_correction_active ON writing_feedback_job(attempt_id,prompt_id)
    WHERE job_kind='correction' AND status IN ('queued','processing','retryable_error','deferred_quota');
CREATE INDEX idx_feedback_job_queue ON writing_feedback_job(status,retry_after_at,created_at);

CREATE TABLE writing_feedback_call (
    call_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES app_user(user_id) ON DELETE CASCADE,
    job_id UUID NOT NULL REFERENCES writing_feedback_job(job_id) ON DELETE CASCADE,
    called_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    outcome VARCHAR(24) NOT NULL CHECK (outcome IN ('success','provider_error','invalid_schema'))
);
CREATE INDEX idx_feedback_call_user_day ON writing_feedback_call(user_id,called_at);
CREATE TABLE writing_feedback_quota_policy (
    policy_version INTEGER PRIMARY KEY,
    daily_call_limit INTEGER NOT NULL CHECK (daily_call_limit BETWEEN 1 AND 10000),
    effective_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE writing_feedback_revision (
    attempt_id UUID NOT NULL REFERENCES learning_attempt(attempt_id) ON DELETE CASCADE,
    prompt_id VARCHAR(120) NOT NULL,
    version SMALLINT NOT NULL CHECK (version IN (1,2)),
    learner_text VARCHAR(4096) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (attempt_id,prompt_id,version)
);

CREATE TABLE review_milestone (
    milestone_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    source_attempt_id UUID NOT NULL REFERENCES learning_attempt(attempt_id) ON DELETE CASCADE,
    milestone_day SMALLINT NOT NULL CHECK (milestone_day IN (1,3,7)),
    timezone_snapshot VARCHAR(64) NOT NULL,
    utc_offset_seconds INTEGER NOT NULL CHECK (utc_offset_seconds BETWEEN -43200 AND 50400),
    due_local_date DATE NOT NULL,
    completed_at TIMESTAMPTZ,
    review_attempt_id UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (source_attempt_id,milestone_day)
);
CREATE INDEX idx_review_milestone_attempt ON review_milestone(source_attempt_id,due_local_date);
CREATE TABLE learner_timezone_preference (
    user_id UUID PRIMARY KEY REFERENCES app_user(user_id) ON DELETE CASCADE,
    timezone_id VARCHAR(64) NOT NULL,
    utc_offset_seconds INTEGER NOT NULL CHECK (utc_offset_seconds BETWEEN -43200 AND 50400),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE learner_timezone_change (
    change_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES app_user(user_id) ON DELETE CASCADE,
    timezone_id VARCHAR(64) NOT NULL,
    utc_offset_seconds INTEGER NOT NULL CHECK (utc_offset_seconds BETWEEN -43200 AND 50400),
    validation_flag BOOLEAN NOT NULL DEFAULT false,
    flag_reason VARCHAR(64),
    changed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_timezone_change_user_recent ON learner_timezone_change(user_id,changed_at DESC);

CREATE TABLE review_attempt (
    review_attempt_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES app_user(user_id) ON DELETE CASCADE,
    source_attempt_id UUID NOT NULL REFERENCES learning_attempt(attempt_id) ON DELETE CASCADE,
    lesson_version INTEGER NOT NULL,
    lesson_snapshot JSONB NOT NULL,
    selected_prompt_id VARCHAR(120) NOT NULL,
    milestone_id UUID REFERENCES review_milestone(milestone_id) ON DELETE SET NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'in_progress' CHECK (status IN ('in_progress','completed')),
    started_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at TIMESTAMPTZ
);
CREATE INDEX idx_review_attempt_user_recent ON review_attempt(user_id,started_at DESC);
CREATE UNIQUE INDEX idx_review_attempt_one_open_per_source ON review_attempt(user_id,source_attempt_id) WHERE status='in_progress';
CREATE TABLE review_answer_draft (
    review_attempt_id UUID NOT NULL REFERENCES review_attempt(review_attempt_id) ON DELETE CASCADE,
    item_kind VARCHAR(20) NOT NULL CHECK (item_kind IN ('vocabulary','listening','writing')),
    item_id VARCHAR(120) NOT NULL,
    answer JSONB NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (review_attempt_id,item_kind,item_id)
);
CREATE TABLE review_submission (
    review_submission_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    review_attempt_id UUID NOT NULL UNIQUE REFERENCES review_attempt(review_attempt_id) ON DELETE CASCADE,
    idempotency_key UUID NOT NULL,
    body_sha256 CHAR(64) NOT NULL,
    request_body JSONB NOT NULL,
    response_body JSONB NOT NULL,
    submitted_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (review_attempt_id,idempotency_key)
);
CREATE TABLE review_point_event (
    event_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES app_user(user_id) ON DELETE CASCADE,
    milestone_id UUID NOT NULL UNIQUE REFERENCES review_milestone(milestone_id) ON DELETE CASCADE,
    review_attempt_id UUID NOT NULL UNIQUE REFERENCES review_attempt(review_attempt_id) ON DELETE CASCADE,
    points SMALLINT NOT NULL DEFAULT 2 CHECK (points=2),
    awarded_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
ALTER TABLE review_milestone ADD CONSTRAINT fk_review_milestone_attempt
    FOREIGN KEY (review_attempt_id) REFERENCES review_attempt(review_attempt_id) ON DELETE SET NULL;

CREATE TABLE review_reminder_preference (
    user_id UUID PRIMARY KEY REFERENCES app_user(user_id) ON DELETE CASCADE,
    enabled BOOLEAN NOT NULL DEFAULT false,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE review_push_device (
    device_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES app_user(user_id) ON DELETE CASCADE,
    device_key VARCHAR(120) NOT NULL,
    push_token VARCHAR(2048) NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (user_id,device_key)
);
CREATE TABLE review_reminder_delivery (
    delivery_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES app_user(user_id) ON DELETE CASCADE,
    device_id UUID NOT NULL REFERENCES review_push_device(device_id) ON DELETE CASCADE,
    local_date DATE NOT NULL,
    timezone_snapshot VARCHAR(64) NOT NULL,
    reminder_window SMALLINT NOT NULL CHECK (reminder_window IN (19,21)),
    milestone_ids UUID[] NOT NULL,
    status VARCHAR(20) NOT NULL CHECK (status IN ('sending','sent','failed')),
    last_error_code VARCHAR(64),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (device_id,local_date,timezone_snapshot,reminder_window)
);

-- Preserve compatibility for completed learner attempts created before V20.
INSERT INTO learner_timezone_preference(user_id,timezone_id,utc_offset_seconds)
SELECT DISTINCT user_id,'Asia/Ho_Chi_Minh',25200 FROM learning_attempt WHERE status='completed'
ON CONFLICT(user_id) DO NOTHING;
INSERT INTO learner_timezone_change(user_id,timezone_id,utc_offset_seconds,validation_flag,flag_reason)
SELECT DISTINCT user_id,'Asia/Ho_Chi_Minh',25200,true,'LEGACY_TIMEZONE_DEFAULTED'
FROM learning_attempt WHERE status='completed';
INSERT INTO review_milestone(source_attempt_id,milestone_day,timezone_snapshot,utc_offset_seconds,due_local_date)
SELECT attempt_id,day,'Asia/Ho_Chi_Minh',25200,(completed_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date + day
FROM learning_attempt CROSS JOIN (VALUES (1),(3),(7)) AS days(day)
WHERE status='completed' AND completed_at IS NOT NULL
ON CONFLICT(source_attempt_id,milestone_day) DO NOTHING;

INSERT INTO writing_feedback_revision(attempt_id,prompt_id,version,learner_text)
SELECT s.attempt_id,answer.value->>'prompt_id',1,answer.value->>'text'
FROM learning_submission s JOIN learning_attempt a ON a.attempt_id=s.attempt_id
CROSS JOIN LATERAL jsonb_array_elements(s.request_body) AS answer(value)
WHERE s.kind='writing' AND a.status='completed'
ON CONFLICT(attempt_id,prompt_id,version) DO NOTHING;
INSERT INTO writing_feedback_job(attempt_id,job_kind,version,request_body)
SELECT s.attempt_id,'initial',1,(
    SELECT jsonb_agg(jsonb_build_object(
        'prompt_id',prompt.value->>'prompt_id','version',1,'prompt',prompt.value,
        'accepted_forms',COALESCE(prompt.value->'accepted_forms','[]'::jsonb),'text',answer.value->>'text') ORDER BY prompt.ordinality)
    FROM jsonb_array_elements(a.lesson_snapshot->'writing') WITH ORDINALITY AS prompt(value,ordinality)
    JOIN jsonb_array_elements(s.request_body) AS answer(value) ON answer.value->>'prompt_id'=prompt.value->>'prompt_id'
)
FROM learning_submission s JOIN learning_attempt a ON a.attempt_id=s.attempt_id
WHERE s.kind='writing' AND a.status='completed'
  AND NOT EXISTS (SELECT 1 FROM writing_feedback_job j WHERE j.attempt_id=s.attempt_id AND j.job_kind='initial');
UPDATE learning_submission s SET response_body=jsonb_set(s.response_body,'{feedback_status}','"queued"'::jsonb)
WHERE s.kind='writing' AND EXISTS (SELECT 1 FROM writing_feedback_job j
    WHERE j.attempt_id=s.attempt_id AND j.job_kind='initial' AND j.status='queued');
