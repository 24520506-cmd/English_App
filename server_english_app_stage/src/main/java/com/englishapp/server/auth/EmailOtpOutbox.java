package com.englishapp.server.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.List;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Encrypted, retryable delivery queue for email OTPs. Raw codes never enter database columns or logs. */
@Component
final class EmailOtpOutbox {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int MAX_ATTEMPTS = 8;
    private final JdbcTemplate db;
    private final EmailOtpSender sender;
    private final OtpProof proof;
    private final byte[] encryptionKey;

    EmailOtpOutbox(JdbcTemplate db, EmailOtpSender sender, OtpProof proof,
            @Value("${app.otp.hmac-secret:}") String otpSecret) {
        this.db = db;
        this.sender = sender;
        this.proof = proof;
        try {
            this.encryptionKey = MessageDigest.getInstance("SHA-256")
                    .digest(("english-app:email-otp-outbox:v1:" + otpSecret).getBytes(StandardCharsets.UTF_8));
        } catch (Exception impossible) {
            throw new IllegalStateException("Unable to initialize email OTP encryption", impossible);
        }
    }

    void enqueue(UUID challengeId, String recipient, String code, String purpose) {
        UUID sendId = db.query("SELECT send_id FROM otp_send_attempt WHERE challenge_id=? "
                        + "AND delivery_state='reserved' ORDER BY attempted_at DESC,send_id DESC LIMIT 1",
                (rs, row) -> rs.getObject(1, UUID.class), challengeId).stream().findFirst()
                .orElseThrow(() -> new IllegalStateException("Reserved OTP send attempt is missing"));
        byte[] nonce = new byte[12]; RANDOM.nextBytes(nonce);
        byte[] encrypted = encrypt(nonce, code);
        db.update("UPDATE otp_email_outbox SET status='failed',last_error='superseded',lease_until=NULL "
                + "WHERE challenge_id=? AND status='pending'", challengeId);
        db.update("UPDATE otp_send_attempt SET delivery_state='failed' WHERE challenge_id=? AND send_id<>? "
                + "AND delivery_state='reserved'", challengeId, sendId);
        db.update("INSERT INTO otp_email_outbox(send_id,challenge_id,recipient,purpose,nonce,encrypted_code) "
                + "VALUES (?,?,?,?,?,?)", sendId, challengeId, recipient, purpose, nonce, encrypted);
    }

    @Scheduled(fixedDelayString = "${app.mail.outbox-poll-ms:3000}")
    void deliverPending() {
        for (int sent = 0; sent < 10; sent++) {
            Job job = claim();
            if (job == null) return;
            deliver(job);
        }
    }

    private Job claim() {
        List<Job> jobs = db.query("WITH candidate AS (SELECT send_id FROM otp_email_outbox "
                        + "WHERE (status='pending' AND next_attempt_at<=now()) "
                        + "OR (status='processing' AND lease_until<now()) "
                        + "ORDER BY next_attempt_at,created_at FOR UPDATE SKIP LOCKED LIMIT 1) "
                        + "UPDATE otp_email_outbox o SET status='processing',lease_until=now()+interval '2 minutes' "
                        + "FROM candidate c WHERE o.send_id=c.send_id "
                        + "RETURNING o.send_id,o.challenge_id,o.recipient,o.purpose,o.nonce,o.encrypted_code,o.attempt_count",
                (rs, row) -> new Job(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                        rs.getString(4), rs.getBytes(5), rs.getBytes(6), rs.getInt(7)));
        return jobs.isEmpty() ? null : jobs.getFirst();
    }

    private void deliver(Job job) {
        String code;
        try {
            code = decrypt(job.nonce(), job.encryptedCode());
            String currentHash = db.query("SELECT verification_hash FROM otp_challenge WHERE challenge_id=? "
                            + "AND used_at IS NULL AND invalidated_at IS NULL AND expires_at>now()",
                    (rs, row) -> rs.getString(1), job.challengeId()).stream().findFirst().orElse(null);
            if (currentHash == null || !currentHash.equals(proof.hash(job.challengeId().toString(), code))) {
                finish(job.sendId(), "failed", "challenge_stale");
                return;
            }
            sender.sendQueued(job.recipient(), code, job.purpose());
            db.update("UPDATE otp_email_outbox SET status='sent',sent_at=now(),lease_until=NULL,last_error=NULL "
                    + "WHERE send_id=?", job.sendId());
            db.update("UPDATE otp_send_attempt SET delivery_state='sent' WHERE send_id=? AND delivery_state='reserved'",
                    job.sendId());
        } catch (RuntimeException failure) {
            retryOrFail(job, failure);
        }
    }

    private void retryOrFail(Job job, RuntimeException failure) {
        int nextAttempt = job.attemptCount() + 1;
        String safeError = failure.getClass().getSimpleName();
        if (nextAttempt >= MAX_ATTEMPTS) {
            finish(job.sendId(), "failed", safeError);
            try {
                String code = decrypt(job.nonce(), job.encryptedCode());
                db.update("UPDATE otp_challenge SET invalidated_at=now() WHERE challenge_id=? "
                                + "AND verification_hash=? AND used_at IS NULL AND invalidated_at IS NULL",
                        job.challengeId(), proof.hash(job.challengeId().toString(), code));
            } catch (RuntimeException ignored) { }
            return;
        }
        int delaySeconds = Math.min(3600, 15 * (1 << Math.min(nextAttempt - 1, 7)));
        db.update("UPDATE otp_email_outbox SET status='pending',attempt_count=?,next_attempt_at=now()+(? * interval '1 second'),"
                        + "lease_until=NULL,last_error=? WHERE send_id=?",
                nextAttempt, delaySeconds, safeError, job.sendId());
    }

    private void finish(UUID sendId, String status, String error) {
        db.update("UPDATE otp_email_outbox SET status=?,attempt_count=attempt_count+1,lease_until=NULL,last_error=? "
                + "WHERE send_id=?", status, error, sendId);
        db.update("UPDATE otp_send_attempt SET delivery_state='failed' WHERE send_id=? AND delivery_state='reserved'", sendId);
    }

    private byte[] encrypt(byte[] nonce, String code) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(encryptionKey, "AES"), new GCMParameterSpec(128, nonce));
            return cipher.doFinal(code.getBytes(StandardCharsets.UTF_8));
        } catch (Exception failure) { throw new IllegalStateException("Unable to encrypt email OTP", failure); }
    }

    private String decrypt(byte[] nonce, byte[] value) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(encryptionKey, "AES"), new GCMParameterSpec(128, nonce));
            return new String(cipher.doFinal(value), StandardCharsets.UTF_8);
        } catch (Exception failure) { throw new IllegalStateException("Unable to decrypt queued email OTP", failure); }
    }

    private record Job(UUID sendId, UUID challengeId, String recipient, String purpose,
            byte[] nonce, byte[] encryptedCode, int attemptCount) { }
}
