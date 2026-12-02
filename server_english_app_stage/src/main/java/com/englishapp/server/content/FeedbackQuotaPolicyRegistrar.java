package com.englishapp.server.content;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class FeedbackQuotaPolicyRegistrar implements ApplicationRunner {
    private final JdbcTemplate db;
    private final int dailyLimit;

    public FeedbackQuotaPolicyRegistrar(JdbcTemplate db,
            @Value("${app.feedback.daily-call-limit:30}") int dailyLimit) {
        this.db = db;
        this.dailyLimit = Math.max(1, Math.min(10_000, dailyLimit));
    }

    @Override public void run(ApplicationArguments args) {
        Integer latest = db.query("SELECT daily_call_limit FROM writing_feedback_quota_policy ORDER BY policy_version DESC LIMIT 1",
                rs -> rs.next() ? rs.getInt(1) : null);
        if (latest != null && latest == dailyLimit) return;
        db.update("INSERT INTO writing_feedback_quota_policy(policy_version,daily_call_limit) "
                        + "SELECT COALESCE(MAX(policy_version),0)+1,? FROM writing_feedback_quota_policy ON CONFLICT(policy_version) DO NOTHING",
                dailyLimit);
    }
}
