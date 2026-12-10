package com.englishapp.server.auth;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
class ContactChangeService {
    private final JdbcTemplate db;
    private final PasswordEncoder passwords;

    private final OtpProof proof;
    private final EmailOtpOutbox emailOutbox;
    private final TransactionTemplate transactions;
    private final int ipHourLimit;

    ContactChangeService(JdbcTemplate db, PasswordEncoder passwords, OtpProof proof,
            EmailOtpOutbox emailOutbox, TransactionTemplate transactions,
            @Value("${app.otp.ip-hour-limit:20}") int ipHourLimit) {
        this.db = db;
        this.passwords = passwords;
        this.proof = proof;
        this.emailOutbox = emailOutbox;
        this.transactions = transactions;
        this.ipHourLimit = ipHourLimit;
    }

    Map<String, Object> start(String accessToken, String kind, String rawValue,
            String currentPassword, String ip) {
        if (currentPassword == null || kind == null || rawValue == null
                || !"email".equalsIgnoreCase(kind.trim())) throw validationFailure();
        String candidate = rawValue.trim().toLowerCase(Locale.ROOT);
        if (candidate.length() > 320 || !candidate.matches("[^\\s@]+@gmail\\.com"))
            throw validationFailure();

        String code = proof.newCode();
        Pending pending = transactions.execute(status -> {
            ContactSession session = lockSessionAccount(accessToken);
            if (!passwords.matches(currentPassword, session.passwordHash())) throw ApiFailure.invalidCredentials();
            String proofToken = TokenCodec.newToken();
            db.update("INSERT INTO reauth_proof(proof_id,user_id,session_id,operation,proof_hash,issued_at,expires_at) "
                    + "VALUES (?,?,?,'contact_change',?,now(),now()+interval '5 minutes')",
                UUID.randomUUID(), session.userId(), session.sessionId(), TokenCodec.sha256(proofToken));
            UUID changeId = db.queryForObject("SELECT start_contact_change(?,?,?,?,?,?)", UUID.class,
                session.userId(), session.sessionId(), TokenCodec.sha256(proofToken), "email", candidate, "gmail");
            if (changeId == null) throw new ApiFailure("CONTACT_ALREADY_LINKED", HttpStatus.CONFLICT,
                "Thông tin liên hệ không thể sử dụng cho tài khoản này.");

            UUID challengeId = UUID.randomUUID();
            Instant issued = Instant.now();
            db.update("INSERT INTO otp_challenge(challenge_id,user_id,change_id,purpose,channel,contact_kind,"
                    + "contact_value,verification_hash,issued_at,expires_at) "
                    + "VALUES (?,?,?,'contact_change','gmail','email',?,?,?,?)",
                challengeId, session.userId(), changeId, candidate, proof.hash(challengeId.toString(), code),
                Timestamp.from(issued), Timestamp.from(issued.plusSeconds(300)));
            Boolean reserved = db.queryForObject("SELECT reserve_otp_send(?,?,'email',?,'gmail',?::inet,?)",
                Boolean.class, challengeId, session.userId(), candidate, ip, ipHourLimit);
            if (!Boolean.TRUE.equals(reserved)) throw limited();
            emailOutbox.enqueue(challengeId, candidate, code, "contact_change");
            return requirePending(session, changeId);
        });
        return payload(pending);
    }

    Map<String, Object> resend(String accessToken, UUID changeId, String ip) {
        String code = proof.newCode();
        Pending pending = transactions.execute(status -> {
            ContactSession session = lockSessionAccount(accessToken);
            Pending current = requirePending(session, changeId);
            Boolean accepted = db.queryForObject("SELECT resend_user_otp(?,?,?,?::inet,?)", Boolean.class,
                current.challengeId(), session.userId(), proof.hash(current.challengeId().toString(), code),
                ip, ipHourLimit);
            if (!Boolean.TRUE.equals(accepted)) throw limited();
            emailOutbox.enqueue(current.challengeId(), current.email(), code, "contact_change");
            return current;
        });
        return payload(pending);
    }

    void verify(String accessToken, UUID changeId, String code) {
        if (code == null || !code.matches("[0-9]{6}")) throw invalidOtp();
        Boolean complete = transactions.execute(status -> {
            ContactSession session = lockSessionAccount(accessToken);
            Pending pending = requirePending(session, changeId);
            return db.queryForObject("SELECT complete_contact_change(?,?,?)", Boolean.class,
                changeId, pending.challengeId(), proof.hash(pending.challengeId().toString(), code));
        });
        if (!Boolean.TRUE.equals(complete)) throw invalidOtp();
    }

    private Pending requirePending(ContactSession session, UUID changeId) {
        return db.query("SELECT c.change_id,c.candidate_value,c.expires_at,o.challenge_id "
                + "FROM pending_contact_change c JOIN reauth_proof p ON p.proof_id=c.reauth_proof_id "
                + "JOIN otp_challenge o ON o.change_id=c.change_id AND o.user_id=c.user_id "
                + "AND o.purpose='contact_change' AND o.contact_value=c.candidate_value "
                + "WHERE c.change_id=? AND c.user_id=? AND p.session_id=? AND c.contact_kind='email' "
                + "AND c.channel='gmail' AND c.completed_at IS NULL AND c.invalidated_at IS NULL "
                + "AND c.expires_at>clock_timestamp() ORDER BY o.issued_at DESC LIMIT 1",
            (rs, row) -> new Pending(rs.getObject(1, UUID.class), rs.getString(2),
                rs.getTimestamp(3).toInstant(), rs.getObject(4, UUID.class)),
            changeId, session.userId(), session.sessionId()).stream().findFirst()
            .orElseThrow(ContactChangeService::invalidOtp);
    }

    private static Map<String, Object> payload(Pending pending) {
        return Map.of("change_id", pending.changeId().toString(), "kind", "email",
            "masked_value", mask(pending.email()), "verification_method", "email_otp",
            "expires_at", pending.expiresAt().toString(),
            "resend_after_at", Instant.now().plusSeconds(60).toString());
    }

    private ContactSession lockSessionAccount(String accessToken) {
        if (accessToken == null || accessToken.isBlank()) throw invalidSession();
        String hash = TokenCodec.sha256(accessToken);
        boolean locked = !db.queryForList("SELECT u.user_id FROM user_session s JOIN app_user u "
                + "ON u.user_id=s.user_id WHERE s.access_token_hash=? FOR UPDATE OF u", UUID.class, hash).isEmpty();
        if (!locked) throw invalidSession();
        var session = db.query("SELECT s.session_id,s.user_id,s.last_activity_at,s.absolute_expires_at,"
                        + "s.access_expires_at,s.revoked_at,s.idle_timeout_seconds,u.password_hash "
                        + "FROM user_session s JOIN app_user u ON u.user_id=s.user_id "
                        + "WHERE s.access_token_hash=? AND u.status='active'",
                (rs, ignored) -> new ContactSession((UUID) rs.getObject("session_id"),
                        (UUID) rs.getObject("user_id"), rs.getTimestamp("last_activity_at").toInstant(),
                        rs.getTimestamp("absolute_expires_at").toInstant(),
                        rs.getTimestamp("access_expires_at").toInstant(),
                        rs.getTimestamp("revoked_at") == null ? null : rs.getTimestamp("revoked_at").toInstant(),
                        rs.getInt("idle_timeout_seconds"), rs.getString("password_hash")),
                hash).stream().findFirst().orElse(null);
        if (session == null || !session.isLive()) throw invalidSession();
        return session;
    }

    private static ApiFailure limited() {
        return new ApiFailure("OTP_RATE_LIMITED", HttpStatus.TOO_MANY_REQUESTS,
            "Chưa thể gửi lại mã. Hãy chờ hoặc bắt đầu yêu cầu mới nếu mã đã hết hạn.");
    }

    private static ApiFailure invalidOtp() {
        return new ApiFailure("OTP_INVALID", HttpStatus.BAD_REQUEST,
            "Mã hoặc yêu cầu đổi Gmail không hợp lệ hoặc đã hết hạn.");
    }

    private record Pending(UUID changeId, String email, Instant expiresAt, UUID challengeId) { }

    private static String mask(String value) {
        int at = value.indexOf('@');
        return value.substring(0, 1) + "***" + value.substring(at);
    }

    private static ApiFailure invalidSession() {
        return new ApiFailure("SESSION_INVALID", HttpStatus.UNAUTHORIZED,
                "Phiên không hợp lệ hoặc đã hết hạn. Vui lòng đăng nhập lại.");
    }

    private static ApiFailure validationFailure() {
        return new ApiFailure("VALIDATION_ERROR", HttpStatus.BAD_REQUEST,
                "Vui lòng kiểm tra thông tin đã nhập.");
    }

    private record ContactSession(UUID sessionId, UUID userId, java.time.Instant lastActivity,
            java.time.Instant absoluteExpiry, java.time.Instant accessExpiry, java.time.Instant revokedAt,
            int idleTimeoutSeconds, String passwordHash) {
        boolean isLive() {
            java.time.Instant now = java.time.Instant.now();
            return revokedAt == null && now.isBefore(accessExpiry) && now.isBefore(absoluteExpiry)
                    && now.isBefore(lastActivity.plusSeconds(idleTimeoutSeconds));
        }
    }
}
