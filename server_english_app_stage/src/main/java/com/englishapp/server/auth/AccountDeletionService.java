package com.englishapp.server.auth;

import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AccountDeletionService {
    private final JdbcTemplate db;
    private final PasswordEncoder passwords;

    public AccountDeletionService(JdbcTemplate db, PasswordEncoder passwords) {
        this.db = db;
        this.passwords = passwords;
    }

    @Transactional
    public void deleteLearner(UUID userId, String currentPassword) {
        Account account = db.query("SELECT username,password_hash,role FROM app_user WHERE user_id=? FOR UPDATE",
                (rs, row) -> new Account(rs.getString(1), rs.getString(2), rs.getString(3)), userId)
                .stream().findFirst().orElseThrow(() -> new ApiFailure("SESSION_INVALID", HttpStatus.UNAUTHORIZED,
                        "Phiên không hợp lệ. Vui lòng đăng nhập lại."));
        if (!"learner".equals(account.role()))
            throw new ApiFailure("FORBIDDEN", HttpStatus.FORBIDDEN, "Chỉ tài khoản học viên có thể tự xóa tài khoản.");
        if (currentPassword == null || !passwords.matches(currentPassword, account.passwordHash()))
            throw ApiFailure.invalidCredentials();

        db.update("DELETE FROM login_failure WHERE username=?", account.username());
        db.update("DELETE FROM public_name_report WHERE reporter_user_id=?", userId);
        db.update("DELETE FROM public_ranking_profile WHERE user_id=?", userId);

        db.update("DELETE FROM activity_point_ledger WHERE user_id=?", userId);
        db.update("DELETE FROM learner_activity_day WHERE user_id=?", userId);
        db.update("DELETE FROM lesson_stage_progress WHERE user_id=?", userId);
        db.update("DELETE FROM learner_timezone_change WHERE user_id=?", userId);
        db.update("DELETE FROM learner_timezone_preference WHERE user_id=?", userId);
        db.update("DELETE FROM learner_preferences WHERE user_id=?", userId);
        db.update("DELETE FROM review_point_event WHERE user_id=?", userId);
        db.update("DELETE FROM review_reminder_delivery WHERE user_id=?", userId);
        db.update("DELETE FROM review_push_device WHERE user_id=?", userId);
        db.update("DELETE FROM review_reminder_preference WHERE user_id=?", userId);
        db.update("DELETE FROM writing_feedback_call WHERE user_id=?", userId);
        db.update("DELETE FROM review_attempt WHERE user_id=?", userId);
        db.update("DELETE FROM learning_attempt WHERE user_id=?", userId);

        db.update("DELETE FROM idempotency_receipt WHERE user_id=?", userId);
        db.update("DELETE FROM security_event WHERE user_id=?", userId);
        db.update("DELETE FROM google_link_attempt WHERE user_id=?", userId);
        db.update("DELETE FROM password_reset_grant WHERE user_id=?", userId);
        db.update("DELETE FROM otp_email_outbox WHERE challenge_id IN "
                + "(SELECT challenge_id FROM otp_challenge WHERE user_id=?) OR send_id IN "
                + "(SELECT send_id FROM otp_send_attempt WHERE user_id=?)", userId, userId);
        db.update("DELETE FROM otp_send_attempt WHERE user_id=?", userId);
        db.update("DELETE FROM otp_challenge WHERE user_id=?", userId);
        db.update("DELETE FROM pending_contact_change WHERE user_id=?", userId);
        db.update("DELETE FROM reauth_proof WHERE user_id=?", userId);
        db.update("DELETE FROM google_identity WHERE user_id=?", userId);
        db.update("DELETE FROM verified_contact_claim WHERE user_id=?", userId);
        db.update("DELETE FROM retired_refresh_token WHERE session_id IN "
                + "(SELECT session_id FROM user_session WHERE user_id=?)", userId);
        db.update("DELETE FROM user_session WHERE user_id=?", userId);

        String anonymousUsername = "deleted_" + userId.toString().replace("-", "").substring(0, 22);
        db.update("UPDATE app_user SET username=?,password_hash=?,email=NULL,phone=NULL,email_verified_at=NULL,"
                        + "phone_verified_at=NULL,display_name=NULL,status='disabled' WHERE user_id=?",
                anonymousUsername, passwords.encode(UUID.randomUUID().toString()), userId);
    }

    private record Account(String username, String passwordHash, String role) { }
}
