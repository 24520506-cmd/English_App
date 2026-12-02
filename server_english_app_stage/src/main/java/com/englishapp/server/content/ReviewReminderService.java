package com.englishapp.server.content;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class ReviewReminderService {
    private final JdbcTemplate db;
    private final PushNotificationSender sender;
    private final TransactionTemplate transactions;
    public ReviewReminderService(JdbcTemplate db, PushNotificationSender sender, PlatformTransactionManager manager) {
        this.db = db; this.sender = sender; this.transactions = new TransactionTemplate(manager);
    }

    private record Candidate(UUID userId, UUID deviceId, String deviceKey, String token, String zone,
            LocalDate localDate, UUID milestoneId) { }
    private record Group(UUID userId, UUID deviceId, String deviceKey, String token, String zone,
            LocalDate localDate, int window) { }

    @Scheduled(cron = "${app.review.reminder-poll-cron:0 * * * * *}")
    public void sendDueReminders() {
        if (!sender.isConfigured()) return;
        List<Candidate> candidates = db.query("SELECT a.user_id,d.device_id,d.device_key,d.push_token,m.timezone_snapshot,"
                        + "m.due_local_date,m.milestone_id FROM review_milestone m "
                        + "JOIN learning_attempt a ON a.attempt_id=m.source_attempt_id "
                        + "JOIN review_reminder_preference p ON p.user_id=a.user_id AND p.enabled=true "
                        + "JOIN review_push_device d ON d.user_id=a.user_id "
                        + "WHERE m.completed_at IS NULL AND m.due_local_date=(now() AT TIME ZONE m.timezone_snapshot)::date "
                        + "AND NOT EXISTS (SELECT 1 FROM lesson_version_revocation rev WHERE rev.content_id=a.content_id)",
                (rs, row) -> new Candidate(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getDate(6).toLocalDate(), rs.getObject(7, UUID.class)));
        Map<Group, List<UUID>> groups = new LinkedHashMap<>();
        for (Candidate candidate : candidates) {
            ZonedDateTime now = ZonedDateTime.now(ZoneId.of(candidate.zone()));
            int window = now.getHour();
            if ((window != 19 && window != 21) || now.getMinute() != 0) continue;
            Group group = new Group(candidate.userId(), candidate.deviceId(), candidate.deviceKey(), candidate.token(),
                    candidate.zone(), candidate.localDate(), window);
            groups.computeIfAbsent(group, ignored -> new ArrayList<>()).add(candidate.milestoneId());
        }
        groups.forEach(this::deliver);
    }

    private void deliver(Group group, List<UUID> milestoneIds) {
        UUID deliveryId = reserve(group, milestoneIds);
        if (deliveryId == null) return;
        try {
            List<UUID> stillDue = stillDue(group, milestoneIds);
            if (stillDue.isEmpty()) { db.update("UPDATE review_reminder_delivery SET status='failed',last_error_code='NO_LONGER_DUE' WHERE delivery_id=?", deliveryId); return; }
            sender.send(group.token(), group.userId(), stillDue, group.window());
            db.update("UPDATE review_reminder_delivery SET status='sent',last_error_code=NULL WHERE delivery_id=?", deliveryId);
        } catch (Exception error) {
            db.update("UPDATE review_reminder_delivery SET status='failed',last_error_code='PUSH_DELIVERY_FAILED' WHERE delivery_id=?", deliveryId);
        }
    }

    private UUID reserve(Group group, List<UUID> milestoneIds) {
        return transactions.execute(tx -> {
            db.update("UPDATE review_reminder_delivery SET status='failed' WHERE status='sending' "
                    + "AND created_at<now()-interval '5 minutes'");
            return db.execute((org.springframework.jdbc.core.ConnectionCallback<UUID>) connection -> {
                String sql = "INSERT INTO review_reminder_delivery(user_id,device_id,local_date,timezone_snapshot,reminder_window,milestone_ids,status) "
                        + "VALUES (?,?,?,?,?,?, 'sending') ON CONFLICT(device_id,local_date,timezone_snapshot,reminder_window) DO UPDATE "
                        + "SET status='sending',milestone_ids=EXCLUDED.milestone_ids,last_error_code=NULL,created_at=now() "
                        + "WHERE review_reminder_delivery.status='failed' RETURNING delivery_id";
                try (java.sql.PreparedStatement statement = connection.prepareStatement(sql)) {
                    statement.setObject(1, group.userId()); statement.setObject(2, group.deviceId());
                    statement.setDate(3, java.sql.Date.valueOf(group.localDate())); statement.setString(4, group.zone());
                    statement.setInt(5, group.window()); statement.setArray(6, connection.createArrayOf("uuid", milestoneIds.toArray()));
                    try (java.sql.ResultSet rs = statement.executeQuery()) { return rs.next() ? rs.getObject(1, UUID.class) : null; }
                }
            });
        });
    }

    private List<UUID> stillDue(Group group, List<UUID> ids) {
        if (ids.isEmpty()) return List.of();
        String marks = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        List<Object> params = new ArrayList<>(); params.add(group.deviceId()); params.add(group.userId()); params.addAll(ids);
        return db.query("SELECT m.milestone_id FROM review_milestone m JOIN learning_attempt a ON a.attempt_id=m.source_attempt_id "
                        + "JOIN review_reminder_preference p ON p.user_id=a.user_id AND p.enabled=true "
                        + "JOIN review_push_device d ON d.user_id=a.user_id AND d.device_id=? "
                        + "WHERE a.user_id=? AND m.milestone_id IN (" + marks + ") AND m.completed_at IS NULL "
                        + "AND m.due_local_date=(now() AT TIME ZONE m.timezone_snapshot)::date AND d.push_token=? "
                        + "AND NOT EXISTS (SELECT 1 FROM lesson_version_revocation rev WHERE rev.content_id=a.content_id)",
                (rs, row) -> rs.getObject(1, UUID.class), append(params, group.token()));
    }

    private static Object[] append(List<Object> values, Object value) {
        values.add(value); return values.toArray();
    }
}
