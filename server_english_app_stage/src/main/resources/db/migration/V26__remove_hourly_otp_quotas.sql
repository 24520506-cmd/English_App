-- Replace rolling hourly OTP quotas with a one-minute cooldown per account and contact.
DROP FUNCTION resend_user_otp(UUID, UUID, CHAR, INET, INTEGER);
DROP FUNCTION reserve_otp_send(UUID, UUID, VARCHAR, VARCHAR, VARCHAR, INET, INTEGER);

CREATE FUNCTION reserve_otp_send(
    p_challenge_id UUID, p_user_id UUID, p_contact_kind VARCHAR,
    p_contact_value VARCHAR, p_channel VARCHAR, p_request_ip INET
) RETURNS BOOLEAN LANGUAGE plpgsql AS $$
DECLARE
    checked_at TIMESTAMPTZ;
    latest_account_send TIMESTAMPTZ;
    latest_contact_send TIMESTAMPTZ;
    challenge otp_challenge%ROWTYPE;
BEGIN
    IF p_request_ip IS NULL THEN RETURN FALSE; END IF;
    PERFORM 1 FROM app_user WHERE user_id = p_user_id FOR UPDATE;
    IF NOT FOUND THEN RETURN FALSE; END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended(p_contact_kind || ':' || p_contact_value, 1));
    SELECT * INTO challenge FROM otp_challenge WHERE challenge_id = p_challenge_id AND user_id = p_user_id
        AND contact_kind = p_contact_kind AND contact_value = p_contact_value
        AND channel = p_channel FOR UPDATE;
    IF NOT FOUND THEN RETURN FALSE; END IF;
    checked_at := clock_timestamp();
    IF challenge.used_at IS NOT NULL OR challenge.invalidated_at IS NOT NULL
        OR checked_at >= challenge.expires_at THEN RETURN FALSE; END IF;
    SELECT max(attempted_at) INTO latest_account_send FROM otp_send_attempt
        WHERE user_id = p_user_id;
    SELECT max(attempted_at) INTO latest_contact_send FROM otp_send_attempt
        WHERE contact_kind = p_contact_kind AND contact_value = p_contact_value;
    IF (latest_account_send IS NOT NULL AND checked_at < latest_account_send + interval '60 seconds')
        OR (latest_contact_send IS NOT NULL AND checked_at < latest_contact_send + interval '60 seconds') THEN
        RETURN FALSE;
    END IF;
    INSERT INTO otp_send_attempt(send_id, challenge_id, user_id, contact_kind,
        contact_value, channel, request_ip, attempted_at, delivery_state)
        VALUES (gen_random_uuid(), p_challenge_id, p_user_id, p_contact_kind,
            p_contact_value, p_channel, p_request_ip, checked_at, 'reserved');
    RETURN TRUE;
END;
$$;

CREATE FUNCTION resend_user_otp(
    p_challenge_id UUID, p_user_id UUID, p_new_verification_hash CHAR(64),
    p_request_ip INET
) RETURNS BOOLEAN LANGUAGE plpgsql AS $$
DECLARE
    challenge otp_challenge%ROWTYPE;
    reserved BOOLEAN;
    issued TIMESTAMPTZ;
BEGIN
    IF p_new_verification_hash IS NULL OR p_new_verification_hash !~ '^[0-9a-f]{64}$' THEN
        RETURN FALSE;
    END IF;
    SELECT * INTO challenge FROM otp_challenge
        WHERE challenge_id = p_challenge_id AND user_id = p_user_id;
    IF NOT FOUND OR challenge.verification_hash = p_new_verification_hash THEN RETURN FALSE; END IF;
    reserved := reserve_otp_send(p_challenge_id, p_user_id, challenge.contact_kind,
        challenge.contact_value, challenge.channel, p_request_ip);
    IF NOT reserved THEN RETURN FALSE; END IF;
    issued := clock_timestamp();
    UPDATE otp_challenge SET verification_hash = p_new_verification_hash,
        issued_at = issued, expires_at = issued + interval '5 minutes'
        WHERE challenge_id = p_challenge_id AND user_id = p_user_id;
    RETURN TRUE;
END;
$$;
