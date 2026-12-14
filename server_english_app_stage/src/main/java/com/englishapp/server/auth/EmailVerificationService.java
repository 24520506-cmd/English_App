package com.englishapp.server.auth;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EmailVerificationService {
    private final JdbcTemplate db;
    private final OtpProof proof;
    private final EmailOtpOutbox outbox;

    EmailVerificationService(JdbcTemplate db, OtpProof proof, EmailOtpOutbox outbox) {
        this.db = db;
        this.proof = proof;
        this.outbox = outbox;
    }

    @Transactional(noRollbackFor = ApiFailure.class)
    public Map<String, Object> create(UUID userId, String ip) {
        String email = currentEmail(userId);
        ensureEmailAvailable(userId, email);
        UUID challenge = UUID.randomUUID();
        String code = proof.newCode();
        Instant now = Instant.now();
        db.update("UPDATE otp_challenge SET invalidated_at=now() WHERE user_id=? "
                + "AND purpose='email_verification' AND used_at IS NULL AND invalidated_at IS NULL", userId);
        db.update("INSERT INTO otp_challenge(challenge_id,user_id,purpose,channel,contact_kind,contact_value,"
                + "verification_hash,issued_at,expires_at) VALUES (?,?,'email_verification','gmail','email',?,?,?,?)",
                challenge, userId, email, proof.hash(challenge.toString(), code),
                Timestamp.from(now), Timestamp.from(now.plusSeconds(300)));
        try {
            reserve(challenge, userId, email, ip);
        } catch (ApiFailure failure) {
            db.update("UPDATE otp_challenge SET invalidated_at=now() WHERE challenge_id=?", challenge);
            throw failure;
        }
        outbox.enqueue(challenge, email, code, "email_verification");
        return Map.of("challenge_id", challenge.toString(), "masked_email", mask(email),
                "resend_after_at", now.plusSeconds(60).toString());
    }

    @Transactional
    public Map<String, Object> resend(UUID userId, UUID challenge, String ip) {
        String email = currentEmail(userId);
        ensureEmailAvailable(userId, email);
        String code = proof.newCode();
        Boolean accepted = db.queryForObject("SELECT CASE WHEN EXISTS (SELECT 1 FROM otp_challenge "
                        + "WHERE challenge_id=? AND user_id=? AND purpose='email_verification' AND contact_value=?) "
                        + "THEN resend_user_otp(?,?,?,?::inet) ELSE false END",
                Boolean.class, challenge, userId, email, challenge, userId,
                proof.hash(challenge.toString(), code), ip);
        if (!Boolean.TRUE.equals(accepted)) throw limited();
        outbox.enqueue(challenge, email, code, "email_verification");
        return Map.of("challenge_id", challenge.toString(), "masked_email", mask(email),
                "resend_after_at", Instant.now().plusSeconds(60).toString());
    }

    @Transactional
    public Map<String, Object> verify(UUID userId, UUID challenge, String code) {
        if (code == null || !code.matches("[0-9]{6}")) throw invalidOtp();
        String email = currentEmail(userId);
        Boolean complete = db.queryForObject("SELECT complete_email_verification(?,?,?,?)", Boolean.class,
                userId, challenge, email, proof.hash(challenge.toString(), code));
        if (!Boolean.TRUE.equals(complete)) {
            ensureEmailAvailable(userId, email);
            throw invalidOtp();
        }
        return Map.of("verified", true, "email", mask(email));
    }

    private void ensureEmailAvailable(UUID userId, String email) {
        Boolean claimed = db.queryForObject("SELECT EXISTS(SELECT 1 FROM verified_contact_claim "
                + "WHERE contact_kind='email' AND normalized_value=? AND user_id<>?)",
                Boolean.class, email, userId);
        if (Boolean.TRUE.equals(claimed)) {
            throw new ApiFailure("EMAIL_ALREADY_IN_USE", HttpStatus.CONFLICT,
                    "Email này đã được xác minh cho tài khoản khác. Hãy dùng tài khoản đó hoặc email khác.");
        }
    }

    private void reserve(UUID challenge, UUID userId, String email, String ip) {
        Boolean accepted = db.queryForObject("SELECT reserve_otp_send(?,?,'email',?,'gmail',?::inet)",
                Boolean.class, challenge, userId, email, ip);
        if (!Boolean.TRUE.equals(accepted)) throw limited();
    }

    private String currentEmail(UUID userId) {
        String email = db.query("SELECT lower(btrim(email)) FROM app_user WHERE user_id=?",
                (rs, ignored) -> rs.getString(1), userId).stream().findFirst().orElse(null);
        if (email == null) throw new ApiFailure("EMAIL_REQUIRED", HttpStatus.BAD_REQUEST,
                "Tài khoản chưa có email.");
        return email;
    }

    private static String mask(String email) {
        int at = email.indexOf('@');
        return email.substring(0, 1) + "***" + email.substring(at);
    }

    private static ApiFailure limited() {
        return new ApiFailure("OTP_RATE_LIMITED", HttpStatus.TOO_MANY_REQUESTS,
                "Vui lòng chờ trước khi yêu cầu mã mới.");
    }

    private static ApiFailure invalidOtp() {
        return new ApiFailure("OTP_INVALID", HttpStatus.BAD_REQUEST,
                "Mã không đúng, đã hết hạn hoặc đã hết lượt thử.");
    }
}
