package com.englishapp.server.content;

import com.englishapp.server.auth.ApiFailure;
import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class AdminLearningService {
    private final JdbcTemplate db;
    private final ObjectMapper json;

    public AdminLearningService(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    public Map<String, Object> recent(String status, PageWindow window) {
        if (!List.of("all", "in_progress", "completed").contains(status))
            throw new ApiFailure("VALIDATION_ERROR", HttpStatus.BAD_REQUEST, "status không hợp lệ.");
        String filter = status.equals("all") ? null : status;
        List<Map<String, Object>> items = db.query("SELECT a.attempt_id,a.user_id,u.username,a.content_id,lc.lesson_id,lc.title,"
                        + "a.lesson_version,a.current_step,a.status,a.started_at,a.completed_at,"
                        + "extract(epoch FROM COALESCE(a.completed_at,now())-a.started_at)::bigint AS elapsed_seconds,"
                        + "f.observed_seconds,f.threshold_seconds FROM learning_attempt a "
                        + "JOIN app_user u ON u.user_id=a.user_id JOIN lesson_content lc ON lc.content_id=a.content_id "
                        + "LEFT JOIN lesson_completion_flag f ON f.attempt_id=a.attempt_id "
                        + "WHERE (?::varchar IS NULL OR a.status=?::varchar) "
                        + "ORDER BY a.started_at DESC,a.attempt_id DESC LIMIT ? OFFSET ?", (rs, row) -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("attempt_id", rs.getObject("attempt_id").toString());
                    item.put("user_id", rs.getObject("user_id").toString());
                    item.put("username", rs.getString("username"));
                    item.put("content_id", rs.getObject("content_id").toString());
                    item.put("lesson_id", rs.getString("lesson_id"));
                    item.put("lesson_title", rs.getString("title"));
                    item.put("lesson_version", rs.getInt("lesson_version"));
                    item.put("current_step", rs.getString("current_step"));
                    item.put("status", rs.getString("status"));
                    item.put("started_at", instant(rs.getTimestamp("started_at")));
                    item.put("completed_at", instant(rs.getTimestamp("completed_at")));
                    item.put("elapsed_seconds", rs.getLong("elapsed_seconds"));
                    item.put("completion_too_fast", rs.getObject("observed_seconds") != null);
                    item.put("observed_seconds", nullableInt(rs.getObject("observed_seconds")));
                    item.put("threshold_seconds", nullableInt(rs.getObject("threshold_seconds")));
                    return item;
                }, filter, filter, window.size(), window.offset());
        Long total = db.queryForObject("SELECT count(*) FROM learning_attempt WHERE (?::varchar IS NULL OR status=?::varchar)",
                Long.class, filter, filter);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("items", items);
        response.put("pagination", window.metadata(total == null ? 0 : total));
        return response;
    }

    public Map<String, Object> detail(UUID attemptId) {
        List<Map<String, Object>> rows = db.query("SELECT a.attempt_id,a.user_id,u.username,a.content_id,lc.lesson_id,lc.title,"
                        + "a.lesson_version,a.current_step,a.status,a.started_at,a.completed_at,"
                        + "extract(epoch FROM COALESCE(a.completed_at,now())-a.started_at)::bigint AS elapsed_seconds,"
                        + "a.lesson_snapshot::text,f.observed_seconds,f.threshold_seconds "
                        + "FROM learning_attempt a JOIN app_user u ON u.user_id=a.user_id "
                        + "JOIN lesson_content lc ON lc.content_id=a.content_id "
                        + "LEFT JOIN lesson_completion_flag f ON f.attempt_id=a.attempt_id WHERE a.attempt_id=?",
                (rs, row) -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("attempt_id", rs.getObject("attempt_id").toString());
                    item.put("user_id", rs.getObject("user_id").toString());
                    item.put("username", rs.getString("username"));
                    item.put("content_id", rs.getObject("content_id").toString());
                    item.put("lesson_id", rs.getString("lesson_id"));
                    item.put("lesson_title", rs.getString("title"));
                    item.put("lesson_version", rs.getInt("lesson_version"));
                    item.put("current_step", rs.getString("current_step"));
                    item.put("status", rs.getString("status"));
                    item.put("started_at", instant(rs.getTimestamp("started_at")));
                    item.put("completed_at", instant(rs.getTimestamp("completed_at")));
                    item.put("elapsed_seconds", rs.getLong("elapsed_seconds"));
                    item.put("completion_too_fast", rs.getObject("observed_seconds") != null);
                    item.put("observed_seconds", nullableInt(rs.getObject("observed_seconds")));
                    item.put("threshold_seconds", nullableInt(rs.getObject("threshold_seconds")));
                    item.put("lesson", parseJson(rs.getString("lesson_snapshot")));
                    return item;
                }, attemptId);
        if (rows.isEmpty()) throw new ApiFailure("ATTEMPT_NOT_FOUND", HttpStatus.NOT_FOUND, "Không tìm thấy lượt học.");
        Map<String, Object> response = rows.get(0);
        response.put("submissions", db.query("SELECT kind,request_body::text,response_body::text,created_at "
                        + "FROM learning_submission WHERE attempt_id=? ORDER BY created_at,submission_id", (rs, row) -> {
                    Map<String, Object> submission = new LinkedHashMap<>();
                    submission.put("kind", rs.getString("kind"));
                    var requestBody = parseJson(rs.getString("request_body"));
                    submission.put("answers", requestBody.path("answers"));
                    submission.put("result", parseJson(rs.getString("response_body")));
                    submission.put("submitted_at", instant(rs.getTimestamp("created_at")));
                    return submission;
                }, attemptId));
        response.put("drafts", db.query("SELECT activity_kind,item_id,answer::text,updated_at FROM learning_answer_draft "
                        + "WHERE attempt_id=? ORDER BY activity_kind,item_id", (rs, row) -> {
                    Map<String, Object> draft = new LinkedHashMap<>();
                    draft.put("kind", rs.getString("activity_kind"));
                    draft.put("item_id", rs.getString("item_id"));
                    draft.put("answer", parseJson(rs.getString("answer")));
                    draft.put("updated_at", instant(rs.getTimestamp("updated_at")));
                    return draft;
                }, attemptId));
        response.put("vocabulary_seen", db.queryForList(
                "SELECT item_id FROM learning_vocabulary_progress WHERE attempt_id=? ORDER BY item_id", String.class, attemptId));
        List<Map<String, Object>> audio = db.query("SELECT audio_asset_id,reported_played_ms,confirmed_at "
                        + "FROM learning_audio_completion WHERE attempt_id=?", (rs, row) -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("audio_asset_id", rs.getString("audio_asset_id"));
                    item.put("reported_played_ms", rs.getLong("reported_played_ms"));
                    item.put("confirmed_at", instant(rs.getTimestamp("confirmed_at")));
                    return item;
                }, attemptId);
        response.put("audio_completion", audio.isEmpty() ? null : audio.get(0));
        return response;
    }

    private JsonNode parseJson(String value) {
        try { return json.readTree(value); }
        catch (Exception e) { throw new IllegalStateException("Stored attempt JSON is invalid.", e); }
    }

    private static String instant(Timestamp timestamp) { return timestamp == null ? null : timestamp.toInstant().toString(); }
    private static Integer nullableInt(Object value) { return value == null ? null : ((Number) value).intValue(); }
}
