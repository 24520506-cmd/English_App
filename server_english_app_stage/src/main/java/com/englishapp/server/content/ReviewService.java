package com.englishapp.server.content;

import com.englishapp.server.auth.ApiFailure;
import com.englishapp.server.auth.TokenCodec;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class ReviewService {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final ProgressService progress;

    public ReviewService(JdbcTemplate db, ObjectMapper json, ProgressService progress) {
        this.db = db; this.json = json; this.progress = progress;
    }

    public Map<String, Object> milestones(UUID userId) {
        List<Map<String, Object>> items = db.query("SELECT m.milestone_id,m.source_attempt_id,m.milestone_day,m.timezone_snapshot,"
                        + "m.due_local_date,m.completed_at,m.review_attempt_id,la.content_id,la.lesson_version,la.lesson_snapshot::text "
                        + ",EXISTS(SELECT 1 FROM lesson_version_revocation rev WHERE rev.content_id=la.content_id) AS revoked "
                        + "FROM review_milestone m JOIN learning_attempt la ON la.attempt_id=m.source_attempt_id "
                        + "WHERE la.user_id=? ORDER BY m.due_local_date,m.milestone_day", (rs, row) -> {
                    UUID sourceAttempt = rs.getObject("source_attempt_id", UUID.class);
                    String zoneId = rs.getString("timezone_snapshot");
                    LocalDate due = rs.getDate("due_local_date").toLocalDate();
                    String status = rs.getBoolean("revoked") ? "revoked" : rs.getTimestamp("completed_at") != null ? "completed"
                            : LocalDate.now(ZoneId.of(zoneId)).isBefore(due) ? "upcoming"
                            : LocalDate.now(ZoneId.of(zoneId)).isAfter(due) ? "expired" : "due_today";
                    JsonNode lesson = read(rs.getString("lesson_snapshot"));
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("milestone_id", rs.getObject("milestone_id").toString());
                    item.put("source_attempt_id", sourceAttempt.toString());
                    item.put("content_id", rs.getObject("content_id").toString());
                    item.put("lesson_version", rs.getInt("lesson_version"));
                    item.put("lesson_title", lesson.path("title").asString(""));
                    item.put("milestone_day", rs.getInt("milestone_day"));
                    item.put("timezone_snapshot", zoneId);
                    item.put("due_local_date", due.toString());
                    item.put("status", status);
                    item.put("review_attempt_id", rs.getObject("review_attempt_id") == null ? null : rs.getObject("review_attempt_id").toString());
                    item.put("completed_at", rs.getTimestamp("completed_at") == null ? null : rs.getTimestamp("completed_at").toInstant().toString());
                    return item;
                }, userId);
        return Map.of("items", items);
    }

    @Transactional
    public Map<String, Object> start(UUID userId, UUID sourceAttemptId) {
        Source source = source(userId, sourceAttemptId);
        ensureNotRevoked(sourceAttemptId);
        db.queryForObject("SELECT attempt_id FROM learning_attempt WHERE user_id=? AND attempt_id=? FOR UPDATE",
                UUID.class, userId, sourceAttemptId);
        List<UUID> open = db.query("SELECT review_attempt_id FROM review_attempt WHERE user_id=? AND source_attempt_id=? "
                        + "AND status='in_progress'", (rs, row) -> rs.getObject(1, UUID.class), userId, sourceAttemptId);
        UUID reviewId;
        if (!open.isEmpty()) reviewId = open.getFirst();
        else {
            JsonNode lesson = read(source.snapshot());
            String promptId = selectPrompt(sourceAttemptId, lesson);
            List<UUID> active = db.query("SELECT milestone_id FROM review_milestone WHERE source_attempt_id=? AND completed_at IS NULL "
                            + "AND due_local_date=(now() AT TIME ZONE timezone_snapshot)::date ORDER BY milestone_day LIMIT 1",
                    (rs, row) -> rs.getObject(1, UUID.class), sourceAttemptId);
            reviewId = db.queryForObject("INSERT INTO review_attempt(user_id,source_attempt_id,lesson_version,lesson_snapshot,selected_prompt_id,milestone_id) "
                            + "VALUES (?,?,?,?::jsonb,?,?) RETURNING review_attempt_id", UUID.class,
                    userId, sourceAttemptId, source.version(), source.snapshot(), promptId, active.isEmpty() ? null : active.getFirst());
        }
        return reviewAttempt(userId, reviewId);
    }

    public Map<String, Object> attempt(UUID userId, UUID reviewId) { return reviewAttempt(userId, reviewId); }

    public String audioRelativePath(UUID userId, UUID reviewId) {
        List<String> paths = db.query("SELECT la.audio_relative_path_snapshot FROM review_attempt r "
                        + "JOIN learning_attempt la ON la.attempt_id=r.source_attempt_id "
                        + "WHERE r.user_id=? AND r.review_attempt_id=? AND NOT EXISTS "
                        + "(SELECT 1 FROM lesson_version_revocation rev WHERE rev.content_id=la.content_id)",
                (rs, row) -> rs.getString(1), userId, reviewId);
        if (paths.isEmpty() || paths.getFirst() == null || paths.getFirst().isBlank()) throw notFound();
        return paths.getFirst();
    }

    @Transactional
    public Map<String, Object> saveDraft(UUID userId, UUID reviewId, String kind, String itemId, JsonNode answer) {
        ReviewData data = reviewData(userId, reviewId);
        if (!"in_progress".equals(data.status())) throw completed();
        ensureNotRevoked(data.sourceAttemptId());
        if (!allowedItem(read(data.snapshot()), data.promptId(), kind, itemId)) throw notFound();
        if (answer == null || answer.toString().length() > 5000) throw validation("Bản nháp ôn tập không hợp lệ.");
        db.update("INSERT INTO review_answer_draft(review_attempt_id,item_kind,item_id,answer) VALUES (?,?,?,?::jsonb) "
                        + "ON CONFLICT(review_attempt_id,item_kind,item_id) DO UPDATE SET answer=EXCLUDED.answer,updated_at=now()",
                reviewId, kind, itemId, answer.toString());
        return Map.of("review_attempt_id", reviewId.toString(), "item_kind", kind, "item_id", itemId, "saved", true);
    }

    @Transactional
    public JsonNode submit(UUID userId, UUID reviewId, UUID key, JsonNode request) {
        ReviewData data = reviewData(userId, reviewId);
        if ("in_progress".equals(data.status())) ensureNotRevoked(data.sourceAttemptId());
        String hash = TokenCodec.sha256(request.toString());
        List<Map<String, Object>> previous = db.query("SELECT body_sha256,response_body::text FROM review_submission "
                        + "WHERE review_attempt_id=? AND idempotency_key=?", (rs, row) -> Map.of(
                        "hash", rs.getString(1).trim(), "body", rs.getString(2)), reviewId, key);
        if (!previous.isEmpty()) {
            if (!previous.getFirst().get("hash").equals(hash)) throw new ApiFailure("IDEMPOTENCY_KEY_REUSED", HttpStatus.CONFLICT,
                    "Idempotency key đã được dùng với nội dung khác.");
            return read((String) previous.getFirst().get("body"));
        }
        String currentStatus = db.queryForObject("SELECT status FROM review_attempt WHERE review_attempt_id=? FOR UPDATE", String.class, reviewId);
        previous = db.query("SELECT body_sha256,response_body::text FROM review_submission WHERE review_attempt_id=? AND idempotency_key=?",
                (rs, row) -> Map.of("hash", rs.getString(1).trim(), "body", rs.getString(2)), reviewId, key);
        if (!previous.isEmpty()) {
            if (!previous.getFirst().get("hash").equals(hash)) throw new ApiFailure("IDEMPOTENCY_KEY_REUSED", HttpStatus.CONFLICT,
                    "Idempotency key đã được dùng với nội dung khác.");
            return read((String) previous.getFirst().get("body"));
        }
        if (!"in_progress".equals(currentStatus)) throw completed();
        JsonNode lesson = read(data.snapshot());
        JsonNode vocabulary = lesson.path("vocabulary");
        JsonNode vocabularyAnswers = request.path("vocabulary");
        if (!vocabulary.isArray() || vocabulary.isEmpty() || !vocabularyAnswers.isArray() || vocabularyAnswers.size() != vocabulary.size())
            throw validation("Hoàn thành phần từ vựng ôn tập trước khi nộp.");
        Set<String> vocabularyIds = new HashSet<>();
        for (JsonNode answer : vocabularyAnswers) {
            String itemId = answer.path("item_id").asString("");
            if (!answer.path("seen").asBoolean(false) || !containsId(vocabulary, "item_id", itemId) || !vocabularyIds.add(itemId))
                throw validation("Đánh dấu đã xem đầy đủ từ vựng ôn tập.");
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("review_attempt_id", reviewId.toString()); response.put("completed", true);
        response.put("vocabulary_reviewed", vocabularyIds.size());
        if (request.has("listening")) {
            addLegacyResults(response, lesson, data.promptId(), request);
        }
        UUID milestone = completeMilestone(userId, reviewId, data.sourceAttemptId());
        int awardedPoints = progress.recordReviewCompletion(userId, data.sourceAttemptId(), reviewId, milestone);
        response.put("milestone_completed", milestone != null); response.put("milestone_id", milestone == null ? "" : milestone.toString());
        response.put("points_awarded", awardedPoints);
        JsonNode stored = json.valueToTree(response);
        db.update("INSERT INTO review_submission(review_attempt_id,idempotency_key,body_sha256,request_body,response_body) "
                        + "VALUES (?,?,?,?::jsonb,?::jsonb)", reviewId, key, hash, request.toString(), stored.toString());
        db.update("UPDATE review_attempt SET status='completed',completed_at=now() WHERE review_attempt_id=?", reviewId);
        return stored;
    }

    private void addLegacyResults(Map<String, Object> response, JsonNode lesson, String promptId, JsonNode request) {
        JsonNode questions = lesson.path("listening").path("questions");
        JsonNode listeningAnswers = request.path("listening");
        String audioAssetId = lesson.path("listening").path("audio_asset_id").asString("");
        long playedMs = request.path("played_ms").asLong(-1);
        long durationMs = audioDuration(lesson, audioAssetId);
        if (durationMs <= 0 || !audioAssetId.equals(request.path("audio_asset_id").asString("") ) || playedMs < durationMs)
            throw validation("Phát hết audio ôn tập trước khi nộp.");
        if (!questions.isArray() || !listeningAnswers.isArray() || questions.size() != listeningAnswers.size())
            throw validation("Trả lời đầy đủ câu hỏi nghe ôn tập.");
        Map<String, String> byQuestion = new LinkedHashMap<>();
        for (JsonNode answer : listeningAnswers) {
            String id = answer.path("question_id").asString("");
            String value = answer.path("answer").asString("").trim();
            if (id.isBlank() || value.isBlank() || byQuestion.putIfAbsent(id, value) != null)
                throw validation("Câu trả lời nghe ôn tập không hợp lệ.");
        }
        List<Map<String, Object>> listeningResult = new ArrayList<>();
        int correct = 0;
        for (JsonNode question : questions) {
            String id = question.path("question_id").asString("");
            String answer = byQuestion.get(id);
            if (answer == null) throw validation("Trả lời đầy đủ câu hỏi nghe ôn tập.");
            Set<String> accepted = new HashSet<>(); accepted.add(normalize(question.path("correct_answer").asString("")));
            if (question.path("accepted_answers").isArray()) question.path("accepted_answers").forEach(value -> accepted.add(normalize(value.asString(""))));
            boolean right = accepted.contains(normalize(answer)); if (right) correct++;
            listeningResult.add(Map.of("question_id", id, "answer", answer, "correct", right,
                    "correct_answer", question.path("correct_answer").asString(""),
                    "explanation", question.path("explanation").asString("")));
        }
        String writing = request.path("writing_text").asString("").trim();
        if (!validSentence(writing)) throw validation("Câu viết ôn tập cần ít nhất 3 từ tiếng Anh và 2 từ khác nhau.");
        JsonNode prompt = findPrompt(lesson.path("writing"), promptId);
        if (prompt == null) throw notFound();
        List<String> forms = stringValues(prompt.path("accepted_forms"));
        boolean used = forms.stream().anyMatch(form -> containsWord(writing, form));
        response.put("correct", correct); response.put("total", questions.size());
        response.put("listening_results", listeningResult);
        response.put("transcript", lesson.path("listening").path("transcript").asString(""));
        response.put("writing", Map.of("prompt_id", promptId, "text", writing,
                "target_forms", forms, "target_used", used,
                "sample_sentence", sampleSentence(lesson.path("vocabulary"), prompt.path("target_item_id").asString(""))));
    }

    public Map<String, Object> history(UUID userId, int page, int size) {
        List<Map<String, Object>> items = db.query("SELECT r.review_attempt_id,r.source_attempt_id,r.lesson_version,r.selected_prompt_id,"
                        + "r.status,r.started_at,r.completed_at,s.response_body::text,lc.title FROM review_attempt r "
                        + "JOIN learning_attempt a ON a.attempt_id=r.source_attempt_id JOIN lesson_content lc ON lc.content_id=a.content_id "
                        + "LEFT JOIN review_submission s ON s.review_attempt_id=r.review_attempt_id WHERE r.user_id=? "
                        + "ORDER BY r.started_at DESC,r.review_attempt_id DESC LIMIT ? OFFSET ?", (rs, row) -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("review_attempt_id", rs.getObject(1).toString()); item.put("source_attempt_id", rs.getObject(2).toString());
                    item.put("lesson_version", rs.getInt(3)); item.put("prompt_id", rs.getString(4));
                    item.put("status", rs.getString(5)); item.put("started_at", rs.getTimestamp(6).toInstant().toString());
                    item.put("completed_at", rs.getTimestamp(7) == null ? null : rs.getTimestamp(7).toInstant().toString());
                    item.put("result", rs.getString(8) == null ? null : read(rs.getString(8)));
                    item.put("lesson_title", rs.getString(9)); return item;
                }, userId, size, (long) page * size);
        Long total = db.queryForObject("SELECT count(*) FROM review_attempt WHERE user_id=?", Long.class, userId);
        long count = total == null ? 0 : total;
        return Map.of("items", items, "page", page, "size", size, "total", count,
                "pagination", new PageWindow(page, size, (long) page * size).metadata(count));
    }

    @Transactional
    public Map<String, Object> preferences(UUID userId) {
        db.update("INSERT INTO review_reminder_preference(user_id,enabled) VALUES (?,false) ON CONFLICT(user_id) DO NOTHING", userId);
        Boolean enabled = db.queryForObject("SELECT enabled FROM review_reminder_preference WHERE user_id=?", Boolean.class, userId);
        List<Map<String, Object>> devices = db.query("SELECT device_key,updated_at FROM review_push_device WHERE user_id=? ORDER BY updated_at DESC",
                (rs, row) -> Map.of("device_key", rs.getString(1), "updated_at", rs.getTimestamp(2).toInstant().toString()), userId);
        return Map.of("enabled", Boolean.TRUE.equals(enabled), "devices", devices);
    }

    @Transactional
    public Map<String, Object> updatePreferences(UUID userId, boolean enabled) {
        db.update("INSERT INTO review_reminder_preference(user_id,enabled) VALUES (?,?) ON CONFLICT(user_id) "
                + "DO UPDATE SET enabled=EXCLUDED.enabled,updated_at=now()", userId, enabled);
        return Map.of("enabled", enabled);
    }

    @Transactional
    public Map<String, Object> upsertDevice(UUID userId, String deviceKey, String token) {
        if (deviceKey == null || deviceKey.isBlank() || deviceKey.length() > 120 || token == null || token.isBlank() || token.length() > 2048)
            throw validation("Thông tin thiết bị nhận nhắc không hợp lệ.");
        db.update("INSERT INTO review_push_device(user_id,device_key,push_token) VALUES (?,?,?) ON CONFLICT(user_id,device_key) "
                + "DO UPDATE SET push_token=EXCLUDED.push_token,updated_at=now()", userId, deviceKey, token);
        return Map.of("device_key", deviceKey, "registered", true);
    }

    @Transactional
    public Map<String, Object> removeDevice(UUID userId, String deviceKey) {
        db.update("DELETE FROM review_push_device WHERE user_id=? AND device_key=?", userId, deviceKey);
        return Map.of("device_key", deviceKey, "removed", true);
    }

    private UUID completeMilestone(UUID userId, UUID reviewId, UUID sourceAttemptId) {
        List<UUID> active = db.query("UPDATE review_milestone SET completed_at=now(),review_attempt_id=? WHERE source_attempt_id=? "
                        + "AND completed_at IS NULL AND due_local_date=(now() AT TIME ZONE timezone_snapshot)::date "
                        + "RETURNING milestone_id", (rs, row) -> rs.getObject(1, UUID.class), reviewId, sourceAttemptId);
        if (active.isEmpty()) return null;
        UUID milestoneId = active.getFirst();
        db.update("UPDATE review_attempt SET milestone_id=? WHERE review_attempt_id=?", milestoneId, reviewId);
        db.update("INSERT INTO review_point_event(user_id,milestone_id,review_attempt_id) VALUES (?,?,?) "
                + "ON CONFLICT(milestone_id) DO NOTHING", userId, milestoneId, reviewId);
        return milestoneId;
    }

    private Map<String, Object> reviewAttempt(UUID userId, UUID reviewId) {
        ReviewData data = reviewData(userId, reviewId);
        JsonNode lesson = read(data.snapshot());
        JsonNode prompt = findPrompt(lesson.path("writing"), data.promptId());
        List<Map<String, Object>> drafts = db.query("SELECT item_kind,item_id,answer::text,updated_at FROM review_answer_draft "
                        + "WHERE review_attempt_id=? ORDER BY item_kind,item_id", (rs, row) -> Map.of(
                        "item_kind", rs.getString(1), "item_id", rs.getString(2), "answer", read(rs.getString(3)),
                        "updated_at", rs.getTimestamp(4).toInstant().toString()), reviewId);
        Map<String, Object> safeListening = Map.of("audio_asset_id", lesson.path("listening").path("audio_asset_id").asString(""),
                "duration_seconds", audioDuration(lesson, lesson.path("listening").path("audio_asset_id").asString("")) / 1000,
                "questions", safeQuestions(lesson.path("listening").path("questions")));
        String targetItemId = prompt == null ? "" : prompt.path("target_item_id").asString("");
        JsonNode targetWord = findVocabularyItem(lesson.path("vocabulary"), targetItemId);
        Map<String, Object> safeWriting = new LinkedHashMap<>();
        safeWriting.put("prompt_id", data.promptId()); safeWriting.put("target_item_id", targetItemId);
        safeWriting.put("accepted_forms", prompt == null ? List.of() : stringValues(prompt.path("accepted_forms")));
        safeWriting.put("scenario", prompt == null ? Map.of() : prompt);
        safeWriting.put("target_headword", targetWord == null ? "" : targetWord.path("headword").asString(""));
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("review_attempt_id", reviewId.toString()); response.put("source_attempt_id", data.sourceAttemptId().toString());
        response.put("lesson_version", data.version()); response.put("status", data.status());
        response.put("selected_prompt_id", data.promptId()); response.put("vocabulary", lesson.path("vocabulary"));
        response.put("listening", safeListening); response.put("writing", safeWriting); response.put("drafts", drafts);
        response.put("started_at", data.startedAt());
        List<String> submitted = db.query("SELECT response_body::text FROM review_submission WHERE review_attempt_id=?",
                (rs, row) -> rs.getString(1), reviewId);
        response.put("submission", submitted.isEmpty() ? null : read(submitted.getFirst()));
        return response;
    }

    private record Source(int version, String snapshot) { }
    private record ReviewData(UUID sourceAttemptId, int version, String snapshot, String promptId, String status, String startedAt) { }

    private Source source(UUID userId, UUID sourceAttemptId) {
        List<Source> rows = db.query("SELECT lesson_version,lesson_snapshot::text FROM learning_attempt WHERE user_id=? "
                        + "AND attempt_id=? AND status='completed'", (rs, row) -> new Source(rs.getInt(1), rs.getString(2)), userId, sourceAttemptId);
        if (rows.isEmpty()) throw notFound();
        return rows.getFirst();
    }

    private boolean isRevoked(UUID sourceAttemptId) {
        Boolean revoked = db.queryForObject("SELECT EXISTS(SELECT 1 FROM learning_attempt a "
                + "JOIN lesson_version_revocation r ON r.content_id=a.content_id WHERE a.attempt_id=?)", Boolean.class, sourceAttemptId);
        return Boolean.TRUE.equals(revoked);
    }

    private void ensureNotRevoked(UUID sourceAttemptId) {
        if (isRevoked(sourceAttemptId)) throw new ApiFailure("LESSON_VERSION_REVOKED", HttpStatus.GONE,
                "Phiên bản bài học này đã bị thu hồi và không thể ôn tập.");
    }

    private ReviewData reviewData(UUID userId, UUID reviewId) {
        List<ReviewData> rows = db.query("SELECT source_attempt_id,lesson_version,lesson_snapshot::text,selected_prompt_id,status,started_at "
                        + "FROM review_attempt WHERE user_id=? AND review_attempt_id=?", (rs, row) -> new ReviewData(
                        rs.getObject(1, UUID.class), rs.getInt(2), rs.getString(3), rs.getString(4), rs.getString(5),
                        rs.getTimestamp(6).toInstant().toString()), userId, reviewId);
        if (rows.isEmpty()) throw notFound();
        return rows.getFirst();
    }

    private String selectPrompt(UUID sourceAttemptId, JsonNode lesson) {
        JsonNode prompts = lesson.path("writing");
        if (!prompts.isArray() || prompts.isEmpty()) throw validation("Bài học chưa có tình huống viết để ôn.");
        List<String> written = db.query("SELECT learner_text FROM writing_feedback_revision WHERE attempt_id=? ORDER BY created_at",
                (rs, row) -> rs.getString(1), sourceAttemptId);
        List<String> missing = new ArrayList<>();
        List<String> feedback = db.query("SELECT response_body::text FROM writing_feedback_job WHERE attempt_id=? AND status='ready' "
                + "AND job_kind='initial'", (rs, row) -> rs.getString(1), sourceAttemptId);
        for (String stored : feedback) {
            JsonNode result = read(stored);
            if (result.isArray()) for (JsonNode item : result) if (item.path("missing_target").isArray())
                item.path("missing_target").forEach(value -> missing.add(value.asString("")));
        }
        List<String> neverUsed = new ArrayList<>();
        List<String> previouslyMissing = new ArrayList<>();
        for (JsonNode prompt : prompts) {
            String id = prompt.path("prompt_id").asString("");
            List<String> forms = new ArrayList<>(stringValues(prompt.path("accepted_forms")));
            String targetItemId = prompt.path("target_item_id").asString("");
            JsonNode words = lesson.path("vocabulary");
            if (words.isArray()) for (JsonNode word : words)
                if (word.path("item_id").asString("").equals(targetItemId)) forms.add(word.path("headword").asString(""));
            boolean used = forms.stream().anyMatch(form -> written.stream().anyMatch(sentence -> containsWord(sentence, form)));
            if (!used) neverUsed.add(id);
            else if (forms.stream().anyMatch(missing::contains)) previouslyMissing.add(id);
        }
        if (!neverUsed.isEmpty()) return neverUsed.getFirst();
        if (!previouslyMissing.isEmpty()) return previouslyMissing.getFirst();
        Integer completedReviews = db.queryForObject("SELECT count(*) FROM review_attempt WHERE source_attempt_id=?", Integer.class, sourceAttemptId);
        int index = Math.floorMod(completedReviews == null ? 0 : completedReviews, prompts.size());
        return prompts.get(index).path("prompt_id").asString("");
    }

    private boolean allowedItem(JsonNode lesson, String promptId, String kind, String itemId) {
        return switch (kind) {
            case "vocabulary" -> containsId(lesson.path("vocabulary"), "item_id", itemId);
            case "listening" -> containsId(lesson.path("listening").path("questions"), "question_id", itemId);
            case "writing" -> promptId.equals(itemId);
            default -> false;
        };
    }
    private static List<Map<String, Object>> safeQuestions(JsonNode questions) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (questions.isArray()) for (JsonNode question : questions) {
            Map<String, Object> safe = new LinkedHashMap<>();
            safe.put("question_id", question.path("question_id").asString(""));
            safe.put("question", question.path("question").asString(question.path("prompt").asString("")));
            safe.put("type", question.path("type").asString("comprehension"));
            if (question.path("sentence").isTextual()) safe.put("sentence", question.path("sentence").asString());
            if (question.path("options").isArray()) safe.put("options", question.path("options"));
            result.add(safe);
        }
        return result;
    }
    private static JsonNode findVocabularyItem(JsonNode items, String id) {
        if (items.isArray()) for (JsonNode item : items) if (item.path("item_id").asString("").equals(id)) return item;
        return null;
    }
    private static String sampleSentence(JsonNode items, String id) {
        JsonNode item = findVocabularyItem(items, id);
        return item == null ? "" : item.path("example").asString("");
    }
    private static JsonNode findPrompt(JsonNode prompts, String id) {
        if (prompts.isArray()) for (JsonNode prompt : prompts) if (prompt.path("prompt_id").asString("").equals(id)) return prompt;
        return null;
    }
    private static boolean containsId(JsonNode array, String field, String id) {
        if (array.isArray()) for (JsonNode item : array) if (item.path(field).asString("").equals(id)) return true;
        return false;
    }
    private static long audioDuration(JsonNode lesson, String id) {
        JsonNode assets = lesson.path("audio_assets");
        if (assets.isArray()) for (JsonNode asset : assets) if (asset.path("asset_id").asString("").equals(id))
            return Math.max(0, (long) (asset.path("duration_seconds").asDouble(0) * 1000));
        return 0;
    }
    private static boolean validSentence(String text) {
        if (text == null || text.isBlank() || text.length() > 4096) return false;
        String[] words = text.split("[^A-Za-z]+"); Set<String> unique = new HashSet<>(); int count = 0;
        for (String word : words) if (!word.isBlank()) { count++; unique.add(word.toLowerCase(Locale.ROOT)); }
        return count >= 3 && unique.size() >= 2;
    }
    private static boolean containsWord(String sentence, String form) {
        if (form == null || form.isBlank()) return false;
        return java.util.regex.Pattern.compile("(?i)(?<![A-Za-z])" + java.util.regex.Pattern.quote(form.trim()) + "(?![A-Za-z])")
                .matcher(sentence).find();
    }
    private static String normalize(String value) { return value == null ? "" : value.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT); }
    private static List<String> stringValues(JsonNode node) {
        List<String> result = new ArrayList<>(); if (node.isArray()) node.forEach(value -> { if (value.isTextual()) result.add(value.asString()); });
        return result;
    }
    private JsonNode read(String value) { try { return json.readTree(value); } catch (Exception e) { throw new IllegalStateException("Invalid stored JSON", e); } }
    private static ApiFailure notFound() { return new ApiFailure("LESSON_NOT_FOUND", HttpStatus.NOT_FOUND, "Không tìm thấy lượt học."); }
    private static ApiFailure validation(String message) { return new ApiFailure("VALIDATION_ERROR", HttpStatus.BAD_REQUEST, message); }
    private static ApiFailure completed() { return new ApiFailure("REVIEW_ALREADY_COMPLETED", HttpStatus.CONFLICT, "Lượt ôn đã hoàn thành."); }
}
