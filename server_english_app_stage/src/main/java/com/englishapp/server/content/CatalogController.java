package com.englishapp.server.content;

import com.englishapp.server.auth.ApiFailure;
import io.swagger.v3.oas.annotations.Operation;
import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/me/catalog")
public class CatalogController {
    private final JdbcTemplate db;
    public CatalogController(JdbcTemplate db) { this.db = db; }

    @GetMapping
    @Operation(summary = "List published lessons with learner progress and preferred topics first")
    Map<String, Object> catalog(Authentication principal, @RequestParam(required = false) String band,
            @RequestParam(required = false) String topic, @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        PageWindow window = PageWindow.of(page, size);
        UUID userId = learnerId(principal);
        String preferredBand = db.query("SELECT p.band FROM learner_preferences p JOIN onboarding_band b "
                        + "ON b.band_id=p.band AND b.active=true WHERE p.user_id=?",
                (rs, row) -> rs.getString(1), userId).stream().findFirst().orElse(null);
        String effectiveBand = clean(band) == null ? preferredBand : clean(band);
        List<String> preferredTopics = db.query("SELECT lpt.topic_id FROM learner_preference_topic lpt "
                        + "JOIN onboarding_topic t ON t.topic_id=lpt.topic_id AND t.active=true "
                        + "WHERE lpt.user_id=? ORDER BY lpt.position", (rs, row) -> rs.getString(1), userId);
        List<Map<String, Object>> topics = db.query("SELECT t.topic_id,t.label,t.sort_order,lpt.position FROM onboarding_topic t "
                        + "LEFT JOIN learner_preference_topic lpt ON lpt.topic_id=t.topic_id AND lpt.user_id=? "
                        + "WHERE t.active=true ORDER BY lpt.position NULLS LAST,t.sort_order,t.topic_id", (rs, row) -> {
                    Map<String, Object> item = new LinkedHashMap<>(); item.put("id", rs.getString(1));
                    item.put("label", rs.getString(2)); item.put("sort_order", rs.getInt(3));
                    item.put("preferred", rs.getObject(4) != null);
                    item.put("preference_order", rs.getObject(4) == null ? null : rs.getInt(4)); return item;
                }, userId);
        List<Map<String, Object>> bands = db.query("SELECT band_id,label,sort_order FROM onboarding_band WHERE active=true "
                        + "ORDER BY sort_order,band_id", (rs, row) -> Map.<String, Object>of(
                        "id", rs.getString(1), "label", rs.getString(2), "sort_order", rs.getInt(3)));
        List<Map<String, Object>> lessons = db.query("SELECT lc.content_id,lc.lesson_id,lc.version,lc.title,lc.payload->>'objective' AS objective,"
                        + "b.label AS band,lc.band_id,t.label AS topic,lc.topic_id,lc.audio_relative_path IS NOT NULL AS has_audio,"
                        + "COALESCE(p.attempts_started,0) AS attempts_started,COALESCE(p.completed,false) AS completed,"
                        + "COALESCE(p.in_progress,false) AS in_progress,p.last_activity_at,p.completed_at "
                        + "FROM lesson_content lc JOIN onboarding_topic t ON t.topic_id=lc.topic_id AND t.active=true "
                        + "JOIN onboarding_band b ON b.band_id=lc.band_id AND b.active=true "
                        + "LEFT JOIN LATERAL (SELECT count(*)::integer AS attempts_started,"
                        + "bool_or(a.status='completed') AS completed,bool_or(a.status='in_progress' AND attempted.status IN ('published','hidden','superseded')) AS in_progress,"
                        + "max(COALESCE(a.completed_at,a.started_at)) AS last_activity_at,"
                        + "max(a.completed_at) FILTER (WHERE a.status='completed') AS completed_at "
                        + "FROM learning_attempt a JOIN lesson_content attempted ON attempted.content_id=a.content_id "
                        + "WHERE a.user_id=? AND attempted.lesson_id=lc.lesson_id) p ON true "
                        + "WHERE lc.status='published' AND (?::varchar IS NULL OR lc.band_id=? OR lower(b.label)=lower(?)) "
                        + "AND (?::varchar IS NULL OR lc.topic_id=? OR lower(t.label)=lower(?)) "
                        + "ORDER BY CASE WHEN EXISTS (SELECT 1 FROM learner_preference_topic preferred "
                        + "WHERE preferred.user_id=? AND preferred.topic_id=lc.topic_id) THEN 0 ELSE 1 END,"
                        + "COALESCE((SELECT position FROM learner_preference_topic preferred WHERE preferred.user_id=? "
                        + "AND preferred.topic_id=lc.topic_id),32767),b.sort_order,t.sort_order,lc.title,lc.lesson_id,lc.content_id LIMIT ? OFFSET ?",
                (rs, row) -> {
                    Map<String, Object> item = new LinkedHashMap<>(); item.put("content_id", rs.getObject("content_id").toString());
                    item.put("lesson_id", rs.getString("lesson_id")); item.put("version", rs.getInt("version"));
                    item.put("title", rs.getString("title")); item.put("objective", rs.getString("objective"));
                    item.put("band", rs.getString("band")); item.put("band_id", rs.getString("band_id"));
                    item.put("topic", rs.getString("topic")); item.put("topic_id", rs.getString("topic_id"));
                    item.put("has_audio", rs.getBoolean("has_audio")); item.put("attempts_started", rs.getInt("attempts_started"));
                    String status = rs.getBoolean("in_progress") ? "in_progress" : rs.getBoolean("completed") ? "completed" : "not_started";
                    item.put("learner_status", status);
                    Timestamp last = rs.getTimestamp("last_activity_at"), done = rs.getTimestamp("completed_at");
                    item.put("last_activity_at", last == null ? null : last.toInstant().toString());
                    item.put("completed_at", done == null ? null : done.toInstant().toString()); return item;
                }, userId, effectiveBand, effectiveBand, effectiveBand, clean(topic), clean(topic), clean(topic), userId, userId,
                window.size(), window.offset());
        Long total = db.queryForObject("SELECT count(*) FROM lesson_content lc "
                        + "JOIN onboarding_topic t ON t.topic_id=lc.topic_id AND t.active=true "
                        + "JOIN onboarding_band b ON b.band_id=lc.band_id AND b.active=true "
                        + "WHERE lc.status='published' AND (?::varchar IS NULL OR lc.band_id=? OR lower(b.label)=lower(?)) "
                        + "AND (?::varchar IS NULL OR lc.topic_id=? OR lower(t.label)=lower(?))", Long.class,
                effectiveBand, effectiveBand, effectiveBand, clean(topic), clean(topic), clean(topic));
        Map<String, Object> filters = new LinkedHashMap<>(); filters.put("band", effectiveBand); filters.put("topic", clean(topic));
        Map<String, Object> response = new LinkedHashMap<>(); response.put("lessons", lessons);
        response.put("topics", topics); response.put("bands", bands); response.put("preferred_topic_ids", preferredTopics);
        response.put("filters", filters);
        response.put("pagination", window.metadata(total == null ? 0 : total));
        return response;
    }

    private static String clean(String value) { return value == null || value.isBlank() ? null : value.trim(); }
    private static UUID learnerId(Authentication principal) {
        boolean learner = principal != null && principal.getAuthorities().stream()
                .anyMatch(authority -> "ROLE_LEARNER".equals(authority.getAuthority()));
        if (!learner) throw new ApiFailure("FORBIDDEN", HttpStatus.FORBIDDEN, "Không có quyền thực hiện thao tác này.");
        return UUID.fromString(principal.getName());
    }
}
