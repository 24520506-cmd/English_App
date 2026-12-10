package com.englishapp.server.content;

import com.englishapp.server.auth.ApiFailure;
import com.englishapp.server.auth.TokenCodec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class WritingFeedbackService {
    private static final Pattern EMAIL = Pattern.compile("(?i)\\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}\\b");
    private static final Pattern VN_PHONE = Pattern.compile("(?<!\\d)(?:\\+?84[\\s-]?(?:\\d[\\s-]?){8,10}|0(?:[\\s-]?\\d){9})(?!\\d)");
    private static final Pattern INTERNATIONAL_PHONE = Pattern.compile("(?<!\\w)\\+(?:\\d[\\s-]?){7,15}\\d?(?!\\w)");
    private final JdbcTemplate db;
    private final ObjectMapper json;

    public WritingFeedbackService(JdbcTemplate db, ObjectMapper json) { this.db = db; this.json = json; }

    public record JobClaim(UUID jobId, UUID userId, String requestBody) { }

    @Transactional
    public JobClaim claimNext() {
        List<JobClaim> rows = db.query("SELECT j.job_id,a.user_id,j.request_body::text FROM writing_feedback_job j "
                        + "JOIN learning_attempt a ON a.attempt_id=j.attempt_id WHERE "
                        + "((j.status IN ('queued','retryable_error') AND j.provider_calls<3 AND (j.retry_after_at IS NULL OR j.retry_after_at<=now())) "
                        + "OR (j.status='deferred_quota' AND j.retry_after_at<=now() AND j.provider_calls<3) "
                        + "OR (j.status='processing' AND j.updated_at<now()-interval '2 minutes' AND j.provider_calls<3)) "
                        + "ORDER BY j.created_at FOR UPDATE OF j SKIP LOCKED LIMIT 1",
                (rs, row) -> new JobClaim(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3)));
        if (rows.isEmpty()) return null;
        JobClaim claim = rows.getFirst();
        db.update("UPDATE writing_feedback_job SET status='processing',updated_at=now() WHERE job_id=?", claim.jobId());
        return claim;
    }

    @Transactional
    public boolean beginProviderCall(JobClaim job) {
        db.queryForObject("SELECT job_id FROM writing_feedback_job WHERE job_id=? FOR UPDATE", UUID.class, job.jobId());
        db.queryForObject("SELECT user_id FROM app_user WHERE user_id=? FOR UPDATE", UUID.class, job.userId());
        Integer limit = db.queryForObject("SELECT COALESCE((SELECT daily_call_limit FROM writing_feedback_quota_policy "
                + "ORDER BY policy_version DESC LIMIT 1),30)", Integer.class);
        Integer callsToday = db.queryForObject("SELECT count(*) FROM writing_feedback_call WHERE user_id=? "
                + "AND called_at >= (date_trunc('day',now() AT TIME ZONE 'UTC') AT TIME ZONE 'UTC')", Integer.class, job.userId());
        if (callsToday != null && limit != null && callsToday >= limit) {
            db.update("UPDATE writing_feedback_job SET status='deferred_quota',retry_after_at="
                            + "((date_trunc('day',now() AT TIME ZONE 'UTC') + interval '1 day') AT TIME ZONE 'UTC'),updated_at=now() "
                            + "WHERE job_id=?", job.jobId());
            updateSubmissionStatus(job.jobId(), "deferred_quota");
            return false;
        }
        db.update("UPDATE writing_feedback_job SET provider_calls=provider_calls+1,updated_at=now() WHERE job_id=?", job.jobId());
        db.update("INSERT INTO writing_feedback_call(user_id,job_id,outcome) VALUES (?,?,'provider_error')", job.userId(), job.jobId());
        return true;
    }

    @Transactional
    public void saveSuccess(JobClaim job, JsonNode rawResponse) {
        JsonNode request = read(job.requestBody());
        JsonNode validated = validateResponse(request, rawResponse);
        db.update("UPDATE writing_feedback_job SET status='ready',response_body=?::jsonb,retry_after_at=NULL,"
                        + "last_error_code=NULL,updated_at=now() WHERE job_id=?", validated.toString(), job.jobId());
        db.update("UPDATE writing_feedback_call SET outcome='success' WHERE call_id=(SELECT call_id FROM writing_feedback_call "
                        + "WHERE job_id=? ORDER BY called_at DESC LIMIT 1)", job.jobId());
        updateSubmissionStatus(job.jobId(), "ready");
    }

    @Transactional
    public void saveFailure(JobClaim job, String errorCode) {
        db.update("UPDATE writing_feedback_call SET outcome=? WHERE call_id=(SELECT call_id FROM writing_feedback_call "
                        + "WHERE job_id=? ORDER BY called_at DESC LIMIT 1)",
                "invalid_schema".equals(errorCode) ? "invalid_schema" : "provider_error", job.jobId());
        Integer calls = db.queryForObject("SELECT provider_calls FROM writing_feedback_job WHERE job_id=?", Integer.class, job.jobId());
        String status = calls != null && calls < 3 ? "retryable_error" : "failed";
        db.update("UPDATE writing_feedback_job SET status=?,retry_after_at=CASE WHEN ?='retryable_error' "
                        + "THEN now()+interval '5 seconds' ELSE NULL END,last_error_code=?,updated_at=now() WHERE job_id=?",
                status, status, errorCode, job.jobId());
        updateSubmissionStatus(job.jobId(), status);
    }

    public JsonNode maskForProvider(JsonNode input) {
        String serialized = input.toString();
        serialized = EMAIL.matcher(serialized).replaceAll("[redacted-email]");
        serialized = VN_PHONE.matcher(serialized).replaceAll("[redacted-phone]");
        serialized = INTERNATIONAL_PHONE.matcher(serialized).replaceAll("[redacted-phone]");
        return read(serialized);
    }

    public Map<String, Object> getFeedback(UUID userId, UUID attemptId) {
        ensureOwner(userId, attemptId);
        List<Map<String, Object>> jobs = db.query("SELECT job_id,job_kind,prompt_id,version,generation,status,response_body::text,retry_after_at,last_error_code "
                        + "FROM writing_feedback_job WHERE attempt_id=? ORDER BY created_at,job_id",
                (rs, row) -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("job_id", rs.getObject(1, UUID.class).toString());
                    item.put("job_kind", rs.getString(2)); item.put("prompt_id", rs.getString(3));
                    item.put("version", rs.getInt(4)); item.put("generation", rs.getInt(5)); item.put("status", rs.getString(6));
                    item.put("feedback", rs.getString(7) == null ? null : read(rs.getString(7)));
                    item.put("retry_after_at", rs.getTimestamp(8) == null ? null : rs.getTimestamp(8).toInstant().toString());
                    item.put("error_code", rs.getString(9));
                    return item;
                }, attemptId);
        List<Map<String, Object>> revisions = db.query("SELECT prompt_id,version,learner_text,created_at FROM writing_feedback_revision "
                        + "WHERE attempt_id=? ORDER BY prompt_id,version", (rs, row) -> Map.of(
                        "prompt_id", rs.getString(1), "version", rs.getInt(2), "text", rs.getString(3),
                        "created_at", rs.getTimestamp(4).toInstant().toString()), attemptId);
        return Map.of("attempt_id", attemptId.toString(), "jobs", jobs, "writing_versions", revisions);
    }

    @Transactional
    public Map<String, Object> retry(UUID userId, UUID attemptId, UUID jobId) {
        ensureOwner(userId, attemptId);
        List<Map<String, Object>> retry = db.query("INSERT INTO writing_feedback_job(attempt_id,job_kind,prompt_id,version,generation,"
                        + "retry_of_job_id,request_body) SELECT attempt_id,job_kind,prompt_id,version,generation+1,job_id,request_body "
                        + "FROM writing_feedback_job WHERE job_id=? AND attempt_id=? AND status='failed' "
                        + "ON CONFLICT(retry_of_job_id) DO NOTHING RETURNING job_id,generation,status",
                (rs, row) -> Map.of("job_id", rs.getObject(1, UUID.class).toString(), "generation", rs.getInt(2), "status", rs.getString(3)),
                jobId, attemptId);
        if (retry.isEmpty()) {
            retry = db.query("SELECT job_id,generation,status FROM writing_feedback_job WHERE retry_of_job_id=?",
                    (rs, row) -> Map.of("job_id", rs.getObject(1, UUID.class).toString(), "generation", rs.getInt(2), "status", rs.getString(3)), jobId);
        }
        if (retry.isEmpty()) throw new ApiFailure("FEEDBACK_NOT_RETRYABLE", HttpStatus.CONFLICT,
                "Chỉ có thể thử lại job nhận xét đã thất bại.");
        return retry.getFirst();
    }

    @Transactional
    public Map<String, Object> correct(UUID userId, UUID attemptId, String promptId, String text) {
        ensureOwner(userId, attemptId);
        db.queryForObject("SELECT attempt_id FROM learning_attempt WHERE user_id=? AND attempt_id=? FOR UPDATE",
                UUID.class, userId, attemptId);
        if (text == null || text.isBlank() || text.length() > 4096 || !isValidSentence(text))
            throw validation("Câu sửa cần ít nhất 3 từ tiếng Anh và không quá 4096 ký tự.");
        Boolean ready = db.queryForObject("SELECT EXISTS(SELECT 1 FROM writing_feedback_job WHERE attempt_id=? "
                + "AND job_kind='initial' AND status='ready')", Boolean.class, attemptId);
        if (!Boolean.TRUE.equals(ready)) throw new ApiFailure("FEEDBACK_NOT_READY", HttpStatus.CONFLICT,
                "Chờ nhận xét bản đầu trước khi gửi câu sửa.");
        String lessonText = db.queryForObject("SELECT lesson_snapshot::text FROM learning_attempt WHERE attempt_id=? AND user_id=?",
                String.class, attemptId, userId);
        JsonNode lesson = read(lessonText);
        JsonNode prompt = findPrompt(lesson.path("writing"), promptId);
        if (prompt == null) throw notFound();
        Boolean already = db.queryForObject("SELECT EXISTS(SELECT 1 FROM writing_feedback_revision WHERE attempt_id=? "
                + "AND prompt_id=? AND version=2)", Boolean.class, attemptId, promptId);
        if (Boolean.TRUE.equals(already)) throw new ApiFailure("CORRECTION_ALREADY_SUBMITTED", HttpStatus.CONFLICT,
                "Mỗi tình huống chỉ nhận một câu sửa.");
        db.update("INSERT INTO writing_feedback_revision(attempt_id,prompt_id,version,learner_text) VALUES (?,?,2,?)",
                attemptId, promptId, text.trim());
        List<String> forms = stringValues(prompt.path("accepted_forms"));
        Map<String, Object> input = Map.of("prompt_id", promptId, "version", 2,
                "prompt", prompt.toString(), "accepted_forms", forms, "text", text.trim());
        UUID jobId = db.queryForObject("INSERT INTO writing_feedback_job(attempt_id,job_kind,prompt_id,version,request_body) "
                        + "VALUES (?,'correction',?,2,?::jsonb) RETURNING job_id", UUID.class,
                attemptId, promptId, json.valueToTree(List.of(input)).toString());
        return Map.of("job_id", jobId.toString(), "prompt_id", promptId, "version", 2, "status", "queued");
    }

    private JsonNode validateResponse(JsonNode request, JsonNode response) {
        if (!request.isArray() || !response.isArray() || request.size() != response.size()) throw invalidSchema();
        Map<String, Set<String>> allowedForms = new LinkedHashMap<>();
        Map<String, Integer> versions = new LinkedHashMap<>();
        for (JsonNode input : request) {
            String id = input.path("prompt_id").asString("");
            Set<String> forms = new HashSet<>();
            forms.addAll(stringValues(input.path("accepted_forms")));
            allowedForms.put(id, forms); versions.put(id, input.path("version").asInt(1));
        }
        Set<String> seen = new HashSet<>();
        for (JsonNode item : response) {
            String id = item.path("prompt_id").asString("");
            if (!allowedForms.containsKey(id) || !seen.add(id) || item.path("version").asInt(-1) != versions.get(id)) throw invalidSchema();
            Set<String> fields = new HashSet<>(); item.properties().forEach(property -> fields.add(property.getKey()));
            if (!fields.equals(Set.of("prompt_id", "version", "grammar_feedback", "usage_feedback",
                    "naturalness_feedback", "missing_target", "suggested_sentence"))) throw invalidSchema();
            requireText(item, "grammar_feedback", 500); requireText(item, "usage_feedback", 500);
            requireText(item, "naturalness_feedback", 500); requireText(item, "suggested_sentence", 300);
            JsonNode missing = item.path("missing_target");
            if (!missing.isArray()) throw invalidSchema();
            Set<String> unique = new HashSet<>();
            for (JsonNode target : missing) {
                String value = target.asString("");
                if (!allowedForms.get(id).contains(value) || !unique.add(value)) throw invalidSchema();
            }
        }
        if (seen.size() != allowedForms.size()) throw invalidSchema();
        return response;
    }

    private static void requireText(JsonNode object, String field, int max) {
        if (!object.path(field).isString() || object.path(field).asString().length() > max) throw invalidSchema();
    }
    private void updateSubmissionStatus(UUID jobId, String status) {
        db.update("UPDATE learning_submission s SET response_body=jsonb_set(s.response_body,'{feedback_status}',to_jsonb(CAST(? AS text))) "
                        + "WHERE s.kind='writing' AND EXISTS (SELECT 1 FROM writing_feedback_job j WHERE j.job_id=? "
                        + "AND j.job_kind='initial' AND j.attempt_id=s.attempt_id)",
                status, jobId);
    }
    private static ApiFailure invalidSchema() { return new ApiFailure("AI_SCHEMA_INVALID", HttpStatus.BAD_GATEWAY, "Nhà cung cấp nhận xét trả dữ liệu không hợp lệ."); }
    private static boolean isValidSentence(String text) {
        String[] words = text.trim().split("[^A-Za-z]+");
        Set<String> distinct = new HashSet<>(); int count = 0;
        for (String word : words) if (!word.isBlank()) { count++; distinct.add(word.toLowerCase(java.util.Locale.ROOT)); }
        return count >= 3 && distinct.size() >= 2;
    }
    private static JsonNode findPrompt(JsonNode prompts, String id) {
        if (prompts.isArray()) for (JsonNode prompt : prompts)
            if (prompt.path("prompt_id").asString("").equals(id)) return prompt;
        return null;
    }
    private static List<String> stringValues(JsonNode values) {
        List<String> result = new ArrayList<>();
        if (values != null && values.isArray()) values.forEach(value -> {
            if (value.isTextual() && !value.asString().isBlank()) result.add(value.asString());
        });
        return result;
    }
    private void ensureOwner(UUID userId, UUID attemptId) {
        Boolean exists = db.queryForObject("SELECT EXISTS(SELECT 1 FROM learning_attempt WHERE user_id=? AND attempt_id=? AND status='completed')",
                Boolean.class, userId, attemptId);
        if (!Boolean.TRUE.equals(exists)) throw notFound();
    }
    private JsonNode read(String value) { try { return json.readTree(value); } catch (Exception e) { throw new IllegalStateException("Invalid stored JSON", e); } }
    private static ApiFailure notFound() { return new ApiFailure("LESSON_NOT_FOUND", HttpStatus.NOT_FOUND, "Không tìm thấy bài học."); }
    private static ApiFailure validation(String message) { return new ApiFailure("VALIDATION_ERROR", HttpStatus.BAD_REQUEST, message); }
}
