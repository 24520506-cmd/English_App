CREATE TABLE otp_email_outbox (
    send_id UUID PRIMARY KEY REFERENCES otp_send_attempt(send_id) ON DELETE CASCADE,
    challenge_id UUID NOT NULL REFERENCES otp_challenge(challenge_id) ON DELETE CASCADE,
    recipient VARCHAR(320) NOT NULL,
    purpose VARCHAR(32) NOT NULL CHECK (purpose IN ('email_verification','password_reset','contact_change')),
    nonce BYTEA NOT NULL,
    encrypted_code BYTEA NOT NULL,
    status VARCHAR(12) NOT NULL DEFAULT 'pending'
        CHECK (status IN ('pending','processing','sent','failed')),
    attempt_count SMALLINT NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    lease_until TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    sent_at TIMESTAMPTZ,
    last_error VARCHAR(80)
);
CREATE INDEX idx_otp_email_outbox_queue ON otp_email_outbox(status,next_attempt_at,created_at);
