CREATE TABLE activity_point_ledger (
    event_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES app_user(user_id) ON DELETE CASCADE,
    event_type VARCHAR(32) NOT NULL CHECK (event_type IN ('lesson_completed','review_milestone_completed')),
    lesson_id VARCHAR(100),
    source_attempt_id UUID REFERENCES learning_attempt(attempt_id) ON DELETE CASCADE,
    milestone_id UUID REFERENCES review_milestone(milestone_id) ON DELETE CASCADE,
    review_attempt_id UUID REFERENCES review_attempt(review_attempt_id) ON DELETE CASCADE,
    local_date DATE NOT NULL,
    timezone_id VARCHAR(64) NOT NULL,
    utc_offset_seconds INTEGER NOT NULL CHECK (utc_offset_seconds BETWEEN -43200 AND 50400),
    awarded_at TIMESTAMPTZ NOT NULL,
    base_points INTEGER NOT NULL CHECK (base_points >= 0),
    awarded_points INTEGER NOT NULL CHECK (awarded_points >= 0 AND awarded_points <= base_points),
    capped_points INTEGER NOT NULL CHECK (capped_points = base_points - awarded_points),
    policy_version INTEGER NOT NULL DEFAULT 1,
    CHECK ((event_type='lesson_completed' AND lesson_id IS NOT NULL AND source_attempt_id IS NOT NULL
                AND milestone_id IS NULL AND review_attempt_id IS NULL)
        OR (event_type='review_milestone_completed' AND lesson_id IS NULL AND source_attempt_id IS NOT NULL
                AND milestone_id IS NOT NULL AND review_attempt_id IS NOT NULL))
);
CREATE UNIQUE INDEX idx_point_lesson_once ON activity_point_ledger(user_id,lesson_id)
    WHERE event_type='lesson_completed';
CREATE UNIQUE INDEX idx_point_milestone_once ON activity_point_ledger(milestone_id)
    WHERE event_type='review_milestone_completed';
CREATE INDEX idx_point_ledger_user_time ON activity_point_ledger(user_id,awarded_at DESC);

CREATE TABLE learner_activity_day (
    user_id UUID NOT NULL REFERENCES app_user(user_id) ON DELETE CASCADE,
    local_date DATE NOT NULL,
    timezone_id VARCHAR(64) NOT NULL,
    utc_offset_seconds INTEGER NOT NULL CHECK (utc_offset_seconds BETWEEN -43200 AND 50400),
    first_activity_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (user_id,local_date)
);
CREATE INDEX idx_learner_activity_day_recent ON learner_activity_day(user_id,local_date DESC);

CREATE TABLE public_ranking_profile (
    profile_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL UNIQUE REFERENCES app_user(user_id) ON DELETE CASCADE,
    public_alias VARCHAR(40) NOT NULL UNIQUE,
    display_name VARCHAR(30),
    first_name_set_at TIMESTAMPTZ,
    last_name_change_at TIMESTAMPTZ,
    hidden_by_admin BOOLEAN NOT NULL DEFAULT false,
    hidden_by UUID REFERENCES app_user(user_id),
    hidden_at TIMESTAMPTZ,
    visibility_reason VARCHAR(500),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK ((hidden_by_admin AND hidden_by IS NOT NULL AND hidden_at IS NOT NULL)
        OR (NOT hidden_by_admin AND hidden_by IS NULL AND hidden_at IS NULL))
);
CREATE TABLE public_name_blocked_term (
    term_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    term VARCHAR(80) NOT NULL UNIQUE,
    active BOOLEAN NOT NULL DEFAULT true,
    created_by UUID NOT NULL REFERENCES app_user(user_id),
    updated_by UUID NOT NULL REFERENCES app_user(user_id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE public_name_report (
    report_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    profile_id UUID NOT NULL REFERENCES public_ranking_profile(profile_id) ON DELETE CASCADE,
    reporter_user_id UUID NOT NULL REFERENCES app_user(user_id) ON DELETE CASCADE,
    reported_name VARCHAR(30) NOT NULL,
    reason VARCHAR(32) NOT NULL CHECK (reason IN ('inappropriate','impersonation','personal_information','other')),
    details VARCHAR(500),
    status VARCHAR(20) NOT NULL DEFAULT 'open' CHECK (status IN ('open','hidden','dismissed')),
    reviewed_by UUID REFERENCES app_user(user_id),
    reviewed_at TIMESTAMPTZ,
    review_note VARCHAR(500),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (reviewed_by IS NULL OR reviewed_by<>reporter_user_id)
);
CREATE UNIQUE INDEX idx_public_name_report_open_once ON public_name_report(profile_id,reporter_user_id) WHERE status='open';
CREATE INDEX idx_public_name_report_queue ON public_name_report(status,created_at);
CREATE TABLE public_name_moderation_event (
    event_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    profile_id UUID REFERENCES public_ranking_profile(profile_id) ON DELETE CASCADE,
    actor_id UUID NOT NULL REFERENCES app_user(user_id),
    action VARCHAR(24) NOT NULL CHECK (action IN ('hidden','unhidden','report_dismissed','term_added','term_disabled')),
    reason VARCHAR(500),
    term_id UUID REFERENCES public_name_blocked_term(term_id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_public_name_moderation_profile ON public_name_moderation_event(profile_id,created_at DESC) WHERE profile_id IS NOT NULL;

CREATE TABLE lesson_completion_flag (
    flag_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    attempt_id UUID NOT NULL UNIQUE REFERENCES learning_attempt(attempt_id) ON DELETE CASCADE,
    observed_seconds INTEGER NOT NULL CHECK (observed_seconds >= 0),
    threshold_seconds INTEGER NOT NULL CHECK (threshold_seconds > 0),
    rule_version INTEGER NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE FUNCTION create_public_ranking_profile() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.role='learner' THEN
        INSERT INTO public_ranking_profile(user_id,public_alias)
        VALUES (NEW.user_id,'Learner-' || upper(substr(replace(gen_random_uuid()::text,'-',''),1,16)))
        ON CONFLICT(user_id) DO NOTHING;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_public_ranking_profile
    AFTER INSERT ON app_user FOR EACH ROW EXECUTE FUNCTION create_public_ranking_profile();
INSERT INTO public_ranking_profile(user_id,public_alias)
SELECT user_id,'Learner-' || upper(substr(replace(gen_random_uuid()::text,'-',''),1,16))
FROM app_user WHERE role='learner' ON CONFLICT(user_id) DO NOTHING;

WITH first_lesson AS (
    SELECT la.attempt_id,la.user_id,lc.lesson_id,la.lesson_snapshot,la.started_at,la.completed_at,
        COALESCE(NULLIF(la.lesson_snapshot->>'band_id',''),lc.band_id,'') AS band_id,
        (SELECT count(*) FROM jsonb_array_elements(CASE WHEN jsonb_typeof(la.lesson_snapshot->'vocabulary')='array'
            THEN la.lesson_snapshot->'vocabulary' ELSE '[]'::jsonb END))::integer AS item_count,
        COALESCE((SELECT rm.timezone_snapshot FROM review_milestone rm WHERE rm.source_attempt_id=la.attempt_id
            ORDER BY rm.milestone_day LIMIT 1),'Asia/Ho_Chi_Minh') AS timezone_id,
        row_number() OVER (PARTITION BY la.user_id,lc.lesson_id ORDER BY la.completed_at,la.attempt_id) AS lesson_no
    FROM learning_attempt la JOIN lesson_content lc ON lc.content_id=la.content_id
    WHERE la.status='completed' AND la.completed_at IS NOT NULL
), scored AS (
    SELECT *, CASE
        WHEN lower(band_id) LIKE 'below%' OR lower(band_id) LIKE 'under%' THEN 2
        WHEN replace(substring(band_id from '^([0-9]+(?:_[0-9]+)?)'),'_','.')::numeric >= 7 THEN 5
        WHEN replace(substring(band_id from '^([0-9]+(?:_[0-9]+)?)'),'_','.')::numeric >= 5.5 THEN 4
        WHEN replace(substring(band_id from '^([0-9]+(?:_[0-9]+)?)'),'_','.')::numeric >= 4 THEN 3
        ELSE 2 END AS points_per_item
    FROM first_lesson WHERE lesson_no=1
), daily AS (
    SELECT *, (completed_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date AS cap_date,
        COALESCE(sum(item_count*points_per_item) OVER (PARTITION BY user_id,(completed_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date
            ORDER BY completed_at,attempt_id ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING),0)::integer AS prior_base
    FROM scored
), awards AS (
    SELECT *, CASE WHEN base_calc<0 THEN 0 ELSE base_calc END AS base_points,
        LEAST(base_calc,GREATEST(0,100-prior_base)) AS awarded_points
    FROM (SELECT *,item_count*points_per_item AS base_calc FROM daily) values_for_award
), zoned AS (
    SELECT *, (completed_at AT TIME ZONE timezone_id)::date AS activity_date,
        extract(epoch FROM ((completed_at AT TIME ZONE timezone_id)-(completed_at AT TIME ZONE 'UTC')))::integer AS offset_seconds
    FROM awards
)
INSERT INTO activity_point_ledger(user_id,event_type,lesson_id,source_attempt_id,local_date,timezone_id,
        utc_offset_seconds,awarded_at,base_points,awarded_points,capped_points)
SELECT user_id,'lesson_completed',lesson_id,attempt_id,activity_date,timezone_id,
    greatest(-43200,least(50400,offset_seconds)),completed_at,base_points,awarded_points,base_points-awarded_points
FROM zoned ON CONFLICT DO NOTHING;

INSERT INTO learner_activity_day(user_id,local_date,timezone_id,utc_offset_seconds,first_activity_at)
SELECT DISTINCT ON (la.user_id,(la.completed_at AT TIME ZONE COALESCE(rm.timezone_snapshot,'Asia/Ho_Chi_Minh'))::date)
    la.user_id,(la.completed_at AT TIME ZONE COALESCE(rm.timezone_snapshot,'Asia/Ho_Chi_Minh'))::date,
    COALESCE(rm.timezone_snapshot,'Asia/Ho_Chi_Minh'),
    greatest(-43200,least(50400,extract(epoch FROM ((la.completed_at AT TIME ZONE COALESCE(rm.timezone_snapshot,'Asia/Ho_Chi_Minh'))
        -(la.completed_at AT TIME ZONE 'UTC')))::integer)),la.completed_at
FROM learning_attempt la LEFT JOIN LATERAL (SELECT timezone_snapshot FROM review_milestone
    WHERE source_attempt_id=la.attempt_id ORDER BY milestone_day LIMIT 1) rm ON true
WHERE la.status='completed' AND la.completed_at IS NOT NULL
ORDER BY la.user_id,(la.completed_at AT TIME ZONE COALESCE(rm.timezone_snapshot,'Asia/Ho_Chi_Minh'))::date,la.completed_at
ON CONFLICT DO NOTHING;
INSERT INTO learner_activity_day(user_id,local_date,timezone_id,utc_offset_seconds,first_activity_at)
SELECT DISTINCT ON (ra.user_id,(ra.completed_at AT TIME ZONE COALESCE(tp.timezone_id,'Asia/Ho_Chi_Minh'))::date)
    ra.user_id,(ra.completed_at AT TIME ZONE COALESCE(tp.timezone_id,'Asia/Ho_Chi_Minh'))::date,
    COALESCE(tp.timezone_id,'Asia/Ho_Chi_Minh'),COALESCE(tp.utc_offset_seconds,25200),ra.completed_at
FROM review_attempt ra LEFT JOIN learner_timezone_preference tp ON tp.user_id=ra.user_id
WHERE ra.status='completed' AND ra.completed_at IS NOT NULL
ORDER BY ra.user_id,(ra.completed_at AT TIME ZONE COALESCE(tp.timezone_id,'Asia/Ho_Chi_Minh'))::date,ra.completed_at
ON CONFLICT DO NOTHING;

INSERT INTO activity_point_ledger(user_id,event_type,source_attempt_id,milestone_id,review_attempt_id,
        local_date,timezone_id,utc_offset_seconds,awarded_at,base_points,awarded_points,capped_points)
SELECT pe.user_id,'review_milestone_completed',rm.source_attempt_id,pe.milestone_id,pe.review_attempt_id,
    rm.due_local_date,rm.timezone_snapshot,rm.utc_offset_seconds,pe.awarded_at,2,2,0
FROM review_point_event pe JOIN review_milestone rm ON rm.milestone_id=pe.milestone_id
ON CONFLICT DO NOTHING;

INSERT INTO lesson_completion_flag(attempt_id,observed_seconds,threshold_seconds)
SELECT la.attempt_id,extract(epoch FROM la.completed_at-la.started_at)::integer,
    COALESCE((SELECT (max((asset.value->>'duration_seconds')::numeric)+30)::integer
        FROM jsonb_array_elements(CASE WHEN jsonb_typeof(la.lesson_snapshot->'audio_assets')='array'
            THEN la.lesson_snapshot->'audio_assets' ELSE '[]'::jsonb END) asset
        WHERE asset.value->>'asset_id'=la.lesson_snapshot->'listening'->>'audio_asset_id'),30)
FROM learning_attempt la
WHERE la.status='completed' AND la.completed_at IS NOT NULL
  AND extract(epoch FROM la.completed_at-la.started_at) < COALESCE((SELECT max((asset.value->>'duration_seconds')::numeric)+30
        FROM jsonb_array_elements(CASE WHEN jsonb_typeof(la.lesson_snapshot->'audio_assets')='array'
            THEN la.lesson_snapshot->'audio_assets' ELSE '[]'::jsonb END) asset
        WHERE asset.value->>'asset_id'=la.lesson_snapshot->'listening'->>'audio_asset_id'),30)
ON CONFLICT(attempt_id) DO NOTHING;
