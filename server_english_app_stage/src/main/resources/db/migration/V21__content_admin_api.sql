ALTER TABLE onboarding_topic
    ADD COLUMN description TEXT,
    ADD COLUMN admin_managed BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN created_by UUID REFERENCES app_user(user_id),
    ADD COLUMN updated_by UUID REFERENCES app_user(user_id),
    ADD COLUMN updated_at TIMESTAMPTZ NOT NULL DEFAULT now();

CREATE TABLE admin_lesson_entry (
    entry_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    created_by UUID NOT NULL REFERENCES app_user(user_id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
ALTER TABLE lesson_content ADD COLUMN admin_entry_id UUID REFERENCES admin_lesson_entry(entry_id) ON DELETE RESTRICT;
CREATE UNIQUE INDEX idx_admin_lesson_version ON lesson_content(admin_entry_id,version) WHERE admin_entry_id IS NOT NULL;
CREATE UNIQUE INDEX idx_admin_lesson_one_published ON lesson_content(admin_entry_id)
    WHERE admin_entry_id IS NOT NULL AND status='published';

CREATE TABLE content_admin_event (
    event_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    entity_kind VARCHAR(20) NOT NULL CHECK (entity_kind IN ('topic','lesson')),
    topic_id VARCHAR(80),
    entry_id UUID REFERENCES admin_lesson_entry(entry_id) ON DELETE SET NULL,
    content_id UUID REFERENCES lesson_content(content_id) ON DELETE SET NULL,
    action VARCHAR(24) NOT NULL CHECK (action IN ('created','updated','published','hidden','revoked','media_uploaded','media_generated','media_approved')),
    actor_id UUID NOT NULL REFERENCES app_user(user_id),
    reason VARCHAR(1000),
    details JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK ((entity_kind='topic' AND topic_id IS NOT NULL AND entry_id IS NULL AND content_id IS NULL)
        OR (entity_kind='lesson' AND entry_id IS NOT NULL AND topic_id IS NULL))
);
CREATE INDEX idx_content_admin_event_topic ON content_admin_event(topic_id,created_at DESC) WHERE topic_id IS NOT NULL;
CREATE INDEX idx_content_admin_event_lesson ON content_admin_event(entry_id,created_at DESC) WHERE entry_id IS NOT NULL;

CREATE TABLE lesson_version_revocation (
    content_id UUID PRIMARY KEY REFERENCES lesson_content(content_id) ON DELETE RESTRICT,
    reason VARCHAR(1000) NOT NULL,
    revoked_by UUID NOT NULL REFERENCES app_user(user_id),
    revoked_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
