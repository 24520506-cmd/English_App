package com.englishapp.server.auth;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

@Service
class ContactChangeService {
    private final JdbcTemplate db;
    private final PasswordEncoder passwords;

    ContactChangeService(JdbcTemplate db, PasswordEncoder passwords) {
        this.db = db;
        this.passwords = passwords;
    }

    Map<String, Object> start(String accessToken, String kind, String rawValue, String currentPassword) {
        if (accessToken == null || accessToken.isBlank() || currentPassword == null
                || kind == null || rawValue == null) throw validationFailure();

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
                TokenCodec.sha256(accessToken)).stream().findFirst().orElse(null);
        if (session == null || !session.isLive()) throw invalidSession();
        db.queryForObject("SELECT user_id FROM app_user WHERE user_id=? FOR UPDATE", UUID.class, session.userId());
        if (!passwords.matches(currentPassword, session.passwordHash())) throw ApiFailure.invalidCredentials();

        String contactKind = kind.trim().toLowerCase(Locale.ROOT);
        if (!"email".equals(contactKind))
            throw validationFailure();
        String channel = "gmail";
        String candidate = rawValue.trim().toLowerCase(Locale.ROOT);
        if (candidate.length() > 320 || !candidate.matches("[^\\s@]+@gmail\\.com"))
            throw validationFailure();

        UUID proofId = UUID.randomUUID();
        String proofToken = TokenCodec.newToken();
        db.update("INSERT INTO reauth_proof(proof_id,user_id,session_id,operation,proof_hash,issued_at,expires_at) "
                        + "VALUES (?,?,?,'contact_change',?,now(),now()+interval '5 minutes')",
                proofId, session.userId(), session.sessionId(), TokenCodec.sha256(proofToken));
        UUID changeId = db.queryForObject("SELECT start_contact_change(?,?,?,?,?,?)", UUID.class,
                session.userId(), session.sessionId(), TokenCodec.sha256(proofToken), contactKind, candidate, channel);
        if (changeId == null) throw new ApiFailure("CONTACT_ALREADY_LINKED", HttpStatus.CONFLICT,
                "Thông tin liên hệ không thể sử dụng cho tài khoản này.");

        return Map.of("change_id", changeId.toString(), "kind", contactKind,
                "masked_value", mask(candidate), "verification_method", "google_oauth",
                "expires_at", java.time.Instant.now().plusSeconds(600).toString());
    }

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
