package com.englishapp.server.content;

import com.englishapp.server.auth.ApiFailure;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Service
public class ProgressService {
    private static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");
    private final JdbcTemplate db;

    public ProgressService(JdbcTemplate db) { this.db = db; }

    @Transactional
    public Map<String, Object> recordLessonCompletion(UUID userId, UUID attemptId, JsonNode lesson, ActivityClock clock) {
        db.queryForObject("SELECT user_id FROM app_user WHERE user_id=? FOR UPDATE", UUID.class, userId);
        String lessonId = lesson.path("lesson_id").asString("");
        Boolean alreadyAwarded = db.queryForObject("SELECT EXISTS(SELECT 1 FROM activity_point_ledger "
                + "WHERE user_id=? AND event_type='lesson_completed' AND lesson_id=?)", Boolean.class, userId, lessonId);
        int items = lesson.path("vocabulary").isArray() ? lesson.path("vocabulary").size() : 0;
        int basePoints = items * pointsPerItem(lesson.path("band_id").asString(""), lesson.path("band").asString(""));
        int awarded = 0;
        if (!Boolean.TRUE.equals(alreadyAwarded)) {
            LocalDate capDate = clock.occurredAt().atZone(VIETNAM).toLocalDate();
            Instant start = capDate.atStartOfDay(VIETNAM).toInstant();
            Instant end = capDate.plusDays(1).atStartOfDay(VIETNAM).toInstant();
            Integer spent = db.queryForObject("SELECT COALESCE(sum(awarded_points),0)::integer FROM activity_point_ledger "
                    + "WHERE user_id=? AND event_type='lesson_completed' AND awarded_at>=? AND awarded_at<?",
                    Integer.class, userId, java.sql.Timestamp.from(start), java.sql.Timestamp.from(end));
            awarded = Math.min(basePoints, Math.max(0, 100 - (spent == null ? 0 : spent)));
            db.update("INSERT INTO activity_point_ledger(user_id,event_type,lesson_id,source_attempt_id,local_date,timezone_id,"
                            + "utc_offset_seconds,awarded_at,base_points,awarded_points,capped_points) "
                            + "VALUES (?,'lesson_completed',?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING",
                    userId, lessonId, attemptId, clock.localDate(), clock.timezoneId(), clock.utcOffsetSeconds(),
                    java.sql.Timestamp.from(clock.occurredAt()), basePoints, awarded, basePoints - awarded);
        }
        recordActivityDay(userId, clock);
        recordCompletionFlag(attemptId, lesson);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("base_points", basePoints); result.put("awarded_points", awarded);
        result.put("capped_points", basePoints - awarded); result.put("lesson_already_awarded", Boolean.TRUE.equals(alreadyAwarded));
        result.put("daily_lesson_points", lessonPointsToday(userId, clock.occurredAt()));
        result.put("daily_cap_resets_at", capResetAt(clock.occurredAt()).toString());
        return result;
    }

    @Transactional

    public int recordReviewCompletion(UUID userId, UUID sourceAttemptId, UUID reviewAttemptId, UUID milestoneId) {
        db.queryForObject("SELECT user_id FROM app_user WHERE user_id=? FOR UPDATE", UUID.class, userId);
        ActivityClock clock = reviewClock(userId, milestoneId);
        recordActivityDay(userId, clock);
        if (milestoneId == null) return 0;
        Boolean alreadyAwarded = db.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM activity_point_ledger points
                    JOIN review_milestone previous ON previous.milestone_id=points.milestone_id
                    JOIN learning_attempt old_attempt ON old_attempt.attempt_id=previous.source_attempt_id
                    JOIN lesson_content old_lesson ON old_lesson.content_id=old_attempt.content_id
                    JOIN review_milestone current ON current.milestone_id=?
                    JOIN learning_attempt current_attempt ON current_attempt.attempt_id=current.source_attempt_id
                    JOIN lesson_content current_lesson ON current_lesson.content_id=current_attempt.content_id
                    WHERE points.user_id=? AND points.event_type='review_milestone_completed'
                      AND old_lesson.lesson_id=current_lesson.lesson_id
                      AND previous.milestone_day=current.milestone_day
                )
                """, Boolean.class, milestoneId, userId);
        if (Boolean.TRUE.equals(alreadyAwarded)) return 0;
        int inserted = db.update("INSERT INTO activity_point_ledger(user_id,event_type,source_attempt_id,milestone_id,review_attempt_id,"
                        + "local_date,timezone_id,utc_offset_seconds,awarded_at,base_points,awarded_points,capped_points) "
                        + "VALUES (?,'review_milestone_completed',?,?,?,?,?,?,?,2,2,0) ON CONFLICT DO NOTHING",
                userId, sourceAttemptId, milestoneId, reviewAttemptId, clock.localDate(), clock.timezoneId(),
                clock.utcOffsetSeconds(), java.sql.Timestamp.from(clock.occurredAt()));
        return inserted == 0 ? 0 : 2;
    }

    public Map<String, Object> summary(UUID userId) {
        ensureProfile(userId);
        Integer started = db.queryForObject("SELECT count(DISTINCT lc.lesson_id) FROM learning_attempt la "
                + "JOIN lesson_content lc ON lc.content_id=la.content_id WHERE la.user_id=?", Integer.class, userId);
        Integer completed = db.queryForObject("SELECT count(DISTINCT lc.lesson_id) FROM learning_attempt la "
                + "JOIN lesson_content lc ON lc.content_id=la.content_id WHERE la.user_id=? AND la.status='completed'", Integer.class, userId);
        Map<String, Object> listening = db.queryForObject("SELECT COALESCE(sum((first_response->>'correct')::integer),0)::integer AS correct, "
                + "COALESCE(sum((first_response->>'total')::integer),0)::integer AS total, "
                + "COALESCE(sum(extra_count),0)::integer AS extra_submissions FROM ("
                + "SELECT s.attempt_id,(array_agg(s.response_body ORDER BY s.created_at))[1] AS first_response, "
                + "greatest(count(*)-1,0) AS extra_count FROM learning_submission s JOIN learning_attempt a ON a.attempt_id=s.attempt_id "
                + "WHERE a.user_id=? AND s.kind='listening' GROUP BY s.attempt_id) x",
                (rs, row) -> {
                    int correct = rs.getInt("correct"), total = rs.getInt("total");
                    Map<String, Object> item = new LinkedHashMap<>(); item.put("first_correct", correct);
                    item.put("first_total", total); item.put("first_accuracy", total == 0 ? null
                            : Math.round(correct * 10000.0 / total) / 100.0);
                    item.put("extra_submissions", rs.getInt("extra_submissions")); return item;
                }, userId);
        Integer writingCount = db.queryForObject("SELECT count(*) FROM writing_feedback_revision r "
                + "JOIN learning_attempt a ON a.attempt_id=r.attempt_id WHERE a.user_id=? AND r.version=1", Integer.class, userId);
        Integer reviews = db.queryForObject("SELECT count(*) FROM review_attempt WHERE user_id=? AND status='completed'", Integer.class, userId);
        Integer totalPoints = db.queryForObject("SELECT COALESCE(sum(awarded_points),0)::integer FROM activity_point_ledger WHERE user_id=?", Integer.class, userId);
        Integer lessonPoints = db.queryForObject("SELECT COALESCE(sum(awarded_points),0)::integer FROM activity_point_ledger "
                + "WHERE user_id=? AND event_type='lesson_completed'", Integer.class, userId);
        Integer reviewPoints = db.queryForObject("SELECT COALESCE(sum(awarded_points),0)::integer FROM activity_point_ledger "
                + "WHERE user_id=? AND event_type='review_milestone_completed'", Integer.class, userId);
        LocalDate today = LocalDate.now(currentZone(userId));
        List<LocalDate> days = db.query("SELECT local_date FROM learner_activity_day WHERE user_id=? AND local_date<=? ORDER BY local_date DESC LIMIT 400",
                (rs, row) -> rs.getDate(1).toLocalDate(), userId, today);
        int streak = streak(days, today);
        Integer current = db.queryForObject("SELECT count(DISTINCT lc.lesson_id) FROM learning_attempt la "
                + "JOIN lesson_content lc ON lc.content_id=la.content_id WHERE la.user_id=? AND la.status='in_progress'", Integer.class, userId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("started_lessons", started == null ? 0 : started); result.put("completed_lessons", completed == null ? 0 : completed);
        result.put("in_progress_lessons", current == null ? 0 : current); result.put("listening", listening);
        result.put("writing_versions", writingCount == null ? 0 : writingCount); result.put("completed_reviews", reviews == null ? 0 : reviews);
        result.put("total_points", totalPoints == null ? 0 : totalPoints);
        result.put("lesson_points", lessonPoints == null ? 0 : lessonPoints);
        result.put("review_points", reviewPoints == null ? 0 : reviewPoints);
        result.put("daily_lesson_points", lessonPointsToday(userId, Instant.now()));
        result.put("daily_lesson_cap", 100); result.put("daily_cap_resets_at", capResetAt(Instant.now()).toString());
        result.put("streak_days", streak);
        result.put("last_active_date", days.isEmpty() ? null : days.getFirst().toString());
        result.put("today", today.toString()); result.put("timezone_id", currentZone(userId).getId());
        return result;
    }

    public Map<String, Object> ranking(UUID userId, String period, int page, int size) {
        if (!List.of("all_time", "week", "month").contains(period)) throw invalid("Period phải là all_time, week hoặc month.");
        if (page < 0 || size < 1 || size > 100) throw invalid("page/size không hợp lệ; size tối đa 100.");
        ensureProfile(userId);
        ZonedDateTime now = ZonedDateTime.now(VIETNAM);
        ZonedDateTime from = switch (period) {
            case "week" -> now.toLocalDate().with(java.time.DayOfWeek.MONDAY).atStartOfDay(VIETNAM);
            case "month" -> now.toLocalDate().withDayOfMonth(1).atStartOfDay(VIETNAM);
            default -> ZonedDateTime.of(1970,1,1,0,0,0,0,VIETNAM);
        };
        ZonedDateTime until = period.equals("week") ? from.plusWeeks(1) : period.equals("month") ? from.plusMonths(1) : now.plusNanos(1);
        String query = "WITH score AS (SELECT user_id,sum(awarded_points)::integer AS points "
                + "FROM activity_point_ledger WHERE awarded_at>=? AND awarded_at<? GROUP BY user_id HAVING sum(awarded_points)>0), "
                + "accuracy AS (SELECT e.user_id,sum((s.response_body->>'correct')::integer)::integer AS correct, "
                + "sum((s.response_body->>'total')::integer)::integer AS total FROM activity_point_ledger e "
                + "JOIN LATERAL (SELECT response_body FROM learning_submission WHERE attempt_id=e.source_attempt_id "
                + "AND kind='listening' ORDER BY created_at LIMIT 1) s ON true "
                + "WHERE e.event_type='lesson_completed' AND e.awarded_at>=? AND e.awarded_at<? GROUP BY e.user_id), "
                + "ranked AS (SELECT row_number() OVER(ORDER BY score.points DESC,profile.profile_id) AS row_num, "
                + "rank() OVER(ORDER BY score.points DESC) AS rank,score.user_id,profile.profile_id,profile.public_alias, "
                + "account.username,"
                + "profile.hidden_by_admin,score.points,accuracy.correct,accuracy.total "
                + "FROM score JOIN public_ranking_profile profile ON profile.user_id=score.user_id "
                + "JOIN app_user account ON account.user_id=score.user_id AND account.status='active' "
                + "LEFT JOIN accuracy ON accuracy.user_id=score.user_id) "
                + "SELECT * FROM ranked WHERE row_num>? AND row_num<=? OR user_id=? ORDER BY row_num";
        long first = (long) page * size;
        List<Map<String, Object>> rows = db.query(query, (rs, row) -> {
            Map<String, Object> item = new LinkedHashMap<>(); item.put("rank", rs.getLong("rank"));
            item.put("public_profile_id", rs.getObject("profile_id").toString());
            String name = rs.getBoolean("hidden_by_admin") ? rs.getString("public_alias")
                    : rs.getString("username");
            item.put("name", name);
            item.put("points", rs.getInt("points"));
            int total = rs.getInt("total"); item.put("first_listening_accuracy", total == 0 ? null
                    : Math.round(rs.getInt("correct") * 10000.0 / total) / 100.0);
            item.put("is_me", userId.equals(rs.getObject("user_id", UUID.class))); return item;
        }, java.sql.Timestamp.from(from.toInstant()), java.sql.Timestamp.from(until.toInstant()),
                java.sql.Timestamp.from(from.toInstant()), java.sql.Timestamp.from(until.toInstant()), first, first + size, userId);
        Long total = db.queryForObject("SELECT count(*) FROM (SELECT l.user_id FROM activity_point_ledger l "
                        + "JOIN public_ranking_profile p ON p.user_id=l.user_id "
                        + "JOIN app_user u ON u.user_id=l.user_id AND u.status='active' "
                        + "WHERE l.awarded_at>=? AND l.awarded_at<? GROUP BY l.user_id HAVING sum(l.awarded_points)>0) ranked",
                Long.class, java.sql.Timestamp.from(from.toInstant()), java.sql.Timestamp.from(until.toInstant()));
        long totalElements = total == null ? 0 : total;
        return Map.of("period", period, "timezone_id", VIETNAM.getId(), "period_start", from.toInstant().toString(),
                "period_end", until.toInstant().toString(), "items", rows, "page", page, "size", size,
                "pagination", new PageWindow(page, size, (long) page * size).metadata(totalElements));
    }

    @Transactional
    public Map<String, Object> profile(UUID userId) {
        ensureProfile(userId);
        return db.queryForObject("SELECT profile_id,public_alias,display_name,first_name_set_at,last_name_change_at,hidden_by_admin "
                + "FROM public_ranking_profile WHERE user_id=?", (rs, row) -> {
                    Map<String, Object> item = new LinkedHashMap<>(); item.put("public_profile_id", rs.getObject(1).toString());
                    item.put("public_alias", rs.getString(2)); item.put("display_name", rs.getString(3));
                    item.put("last_name_change_at", rs.getTimestamp(5) == null ? null : rs.getTimestamp(5).toInstant().toString());
                    item.put("hidden_by_admin", rs.getBoolean(6));
                    item.put("next_change_at", nextChange(rs.getTimestamp(5) == null ? rs.getTimestamp(4) : rs.getTimestamp(5)));
                    return item;
                }, userId);
    }

    private void recordActivityDay(UUID userId, ActivityClock clock) {
        db.update("INSERT INTO learner_activity_day(user_id,local_date,timezone_id,utc_offset_seconds,first_activity_at) "
                        + "VALUES (?,?,?,?,?) ON CONFLICT(user_id,local_date) DO NOTHING",
                userId, clock.localDate(), clock.timezoneId(), clock.utcOffsetSeconds(), java.sql.Timestamp.from(clock.occurredAt()));
    }

    private void recordCompletionFlag(UUID attemptId, JsonNode lesson) {
        double duration = 0;
        String audioId = lesson.path("listening").path("audio_asset_id").asString("");
        JsonNode assets = lesson.path("audio_assets");
        if (assets.isArray()) for (JsonNode asset : assets)
            if (audioId.equals(asset.path("asset_id").asString(""))) duration = asset.path("duration_seconds").asDouble(0);
        int threshold = (int) Math.ceil(Math.max(0, duration) + 30);
        Integer elapsed = db.queryForObject("SELECT extract(epoch FROM completed_at-started_at)::integer FROM learning_attempt WHERE attempt_id=?",
                Integer.class, attemptId);
        if (elapsed != null && elapsed < threshold) db.update("INSERT INTO lesson_completion_flag(attempt_id,observed_seconds,threshold_seconds) "
                + "VALUES (?,?,?) ON CONFLICT(attempt_id) DO NOTHING", attemptId, elapsed, threshold);
    }

    private ActivityClock reviewClock(UUID userId, UUID milestoneId) {
        if (milestoneId != null) {
            List<ActivityClock> clocks = db.query("SELECT timezone_snapshot,utc_offset_seconds,due_local_date "
                    + "FROM review_milestone WHERE milestone_id=?", (rs, row) -> new ActivityClock(rs.getString(1),
                    rs.getInt(2), rs.getDate(3).toLocalDate(), Instant.now()), milestoneId);
            if (!clocks.isEmpty()) return clocks.getFirst();
        }
        ZoneId zone = currentZone(userId); ZonedDateTime now = ZonedDateTime.now(zone);
        return new ActivityClock(zone.getId(), now.getOffset().getTotalSeconds(), now.toLocalDate(), now.toInstant());
    }

    private int lessonPointsToday(UUID userId, Instant now) {
        LocalDate date = now.atZone(VIETNAM).toLocalDate();
        Integer points = db.queryForObject("SELECT COALESCE(sum(awarded_points),0)::integer FROM activity_point_ledger "
                + "WHERE user_id=? AND event_type='lesson_completed' AND awarded_at>=? AND awarded_at<?", Integer.class,
                userId, java.sql.Timestamp.from(date.atStartOfDay(VIETNAM).toInstant()),
                java.sql.Timestamp.from(date.plusDays(1).atStartOfDay(VIETNAM).toInstant()));
        return points == null ? 0 : points;
    }

    private static Instant capResetAt(Instant now) { return now.atZone(VIETNAM).toLocalDate().plusDays(1).atStartOfDay(VIETNAM).toInstant(); }
    private ZoneId currentZone(UUID userId) {
        List<String> values = db.query("SELECT timezone_id FROM learner_timezone_preference WHERE user_id=?",
                (rs, row) -> rs.getString(1), userId);
        try { return values.isEmpty() ? VIETNAM : ZoneId.of(values.getFirst()); }
        catch (RuntimeException invalid) { return VIETNAM; }
    }
    private void ensureProfile(UUID userId) {
        db.update("INSERT INTO public_ranking_profile(user_id,public_alias) VALUES (?,?) ON CONFLICT(user_id) DO NOTHING",
                userId, "Learner-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16).toUpperCase(java.util.Locale.ROOT));
    }
    private static int pointsPerItem(String bandId, String label) {
        String normalized = (bandId + " " + label).toLowerCase(java.util.Locale.ROOT);
        if (normalized.contains("below") || normalized.contains("under") || normalized.contains("0_4")) return 2;
        Matcher matcher = Pattern.compile("(\\d+(?:[._]\\d+)?)").matcher(normalized);
        double lower = matcher.find() ? Double.parseDouble(matcher.group(1).replace('_','.')) : 0;
        if (lower >= 7) return 5;
        if (lower >= 5.5) return 4;
        if (lower >= 4) return 3;
        return 2;
    }
    private static int streak(List<LocalDate> dates, LocalDate today) {
        if (dates.isEmpty()) return 0;
        LocalDate expected = dates.getFirst().equals(today) ? today : today.minusDays(1);
        int count = 0;
        for (LocalDate date : dates) {
            if (!date.equals(expected)) break;
            count++; expected = expected.minusDays(1);
        }
        return count;
    }
    private static String nextChange(java.sql.Timestamp lastChange) {
        return lastChange == null ? null : lastChange.toInstant().plus(java.time.Duration.ofHours(720)).toString();
    }
    private static ApiFailure invalid(String message) { return new ApiFailure("VALIDATION_ERROR", HttpStatus.BAD_REQUEST, message); }
}
