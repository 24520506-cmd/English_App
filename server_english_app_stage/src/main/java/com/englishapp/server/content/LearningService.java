package com.englishapp.server.content;

import com.englishapp.server.auth.ApiFailure;
import com.englishapp.server.auth.TokenCodec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.Instant;
import java.sql.Timestamp;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class LearningService {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final ProgressService progress;
    private final EnglishLanguageHintService languageHints;

    public LearningService(JdbcTemplate db, ObjectMapper json, ProgressService progress,
            EnglishLanguageHintService languageHints) {
        this.db = db;
        this.json = json;
        this.progress = progress;
        this.languageHints = languageHints;
    }

    @Transactional
    public Map<String, Object> start(UUID userId, UUID contentId) {
        db.query("SELECT pg_advisory_xact_lock(hashtextextended('start-learning:' || ?::text, 0))",
                (rs, row) -> null, userId);
        List<UUID> resumable = db.query("SELECT a.content_id,a.attempt_id FROM learning_attempt a "
                + "JOIN lesson_content existing ON existing.content_id=a.content_id "
                + "JOIN lesson_content requested ON requested.content_id=? AND requested.lesson_id=existing.lesson_id "
                + "WHERE a.user_id=? AND a.status='in_progress' AND existing.status IN ('published','hidden','superseded') "
                + "AND requested.status IN ('published','hidden','superseded') "
                + "ORDER BY (a.content_id=?) DESC,a.started_at DESC,a.attempt_id DESC LIMIT 1",
                (rs, row) -> List.of(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)),
                contentId, userId, contentId).stream().findFirst().orElse(List.of());
        if (!resumable.isEmpty()) return attempt(userId, resumable.get(0), resumable.get(1));
        ensurePublished(contentId);
        db.update("INSERT INTO learning_attempt(user_id,content_id,lesson_version,lesson_snapshot,audio_relative_path_snapshot) "
                        + "SELECT ?,content_id,version,payload,audio_relative_path FROM lesson_content WHERE content_id=? AND status='published' "
                        + "ON CONFLICT (user_id,content_id) WHERE status='in_progress' DO NOTHING",
                userId, contentId);
        UUID attempt = db.queryForObject("SELECT attempt_id FROM learning_attempt WHERE user_id=? AND content_id=? "
                + "AND status='in_progress'", UUID.class, userId, contentId);
        return attempt(userId, contentId, attempt);
    }

    public Map<String, Object> attempt(UUID userId, UUID contentId, UUID attemptId) {
        ensureAttemptOwner(userId, contentId, attemptId);
        String payload = db.queryForObject("SELECT la.lesson_snapshot::text FROM learning_attempt la "
                        + "WHERE la.user_id=? AND la.content_id=? AND la.attempt_id=?",
                String.class, userId, contentId, attemptId);
        JsonNode lesson = read(payload);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("attempt_id", attemptId.toString());
        result.put("content_id", contentId.toString());
        result.put("current_step", db.queryForObject("SELECT current_step FROM learning_attempt WHERE attempt_id=?", String.class, attemptId));
        result.put("status", db.queryForObject("SELECT status FROM learning_attempt WHERE attempt_id=?", String.class, attemptId));
        result.put("progress", progress(attemptId, lesson));
        result.put("content_revoked", Boolean.TRUE.equals(db.queryForObject(
                "SELECT status='revoked' FROM lesson_content WHERE content_id=?", Boolean.class, contentId)));
        result.put("lesson", learnerLesson(lesson));
        result.put("listening_submissions", db.query("SELECT response_body::text FROM learning_submission "
                        + "WHERE attempt_id=? AND kind='listening' ORDER BY created_at",
                (rs, n) -> read(rs.getString(1)), attemptId));
        result.put("writing_submission", db.query("SELECT response_body::text FROM learning_submission "
                        + "WHERE attempt_id=? AND kind='writing' ORDER BY created_at LIMIT 1",
                (rs, n) -> read(rs.getString(1)), attemptId).stream().findFirst().orElse(null));
        result.put("listening_drafts", drafts(attemptId, "listening"));
        result.put("writing_drafts", writingDrafts(attemptId, lesson));
        return result;
    }

    @Transactional
    public Map<String, Object> markVocabulary(UUID userId, UUID contentId, UUID attemptId, String itemId, boolean seen) {
        JsonNode lesson = attemptLesson(userId, contentId, attemptId);
        ensureAttemptOpen(attemptId);
        if (!containsId(lesson.path("vocabulary"), "item_id", itemId)) throw validation("Không tìm thấy từ vựng trong bài học.");
        if (seen) db.update("INSERT INTO learning_vocabulary_progress(attempt_id,item_id) VALUES (?,?) "
                + "ON CONFLICT (attempt_id,item_id) DO NOTHING", attemptId, itemId);
        else db.update("DELETE FROM learning_vocabulary_progress WHERE attempt_id=? AND item_id=?", attemptId, itemId);
        Map<String, Object> progress = progress(attemptId, lesson);
        boolean complete = Boolean.TRUE.equals(progress.get("vocabulary_completed"));
        if (complete) db.update("UPDATE learning_attempt SET current_step=CASE WHEN current_step='vocabulary' "
                + "THEN 'listening' ELSE current_step END WHERE attempt_id=?", attemptId);
        return Map.of("attempt_id", attemptId.toString(), "item_id", itemId,
                "seen", seen, "vocabulary_completed", complete,
                "current_step", db.queryForObject("SELECT current_step FROM learning_attempt WHERE attempt_id=?", String.class, attemptId));
    }

    @Transactional
    public Map<String, Object> saveListeningDraft(UUID userId, UUID contentId, UUID attemptId, String questionId, String answer) {
        JsonNode lesson = attemptLesson(userId, contentId, attemptId);
        ensureAttemptOpen(attemptId);
        if (!vocabularyComplete(attemptId, lesson)) throw validation("Hoàn thành phần từ vựng trước khi lưu câu trả lời nghe.");
        if (!containsId(lesson.path("listening").path("questions"), "question_id", questionId))
            throw validation("Không tìm thấy câu hỏi nghe trong bài học.");
        if (answer == null || answer.length() > 4000) throw validation("Câu trả lời nghe không hợp lệ.");
        saveDraft(attemptId, "listening", questionId, json.valueToTree(Map.of("answer", answer)));
        return Map.of("attempt_id", attemptId.toString(), "question_id", questionId, "saved", true);
    }

    @Transactional
    public Map<String, Object> saveWritingDraft(UUID userId, UUID contentId, UUID attemptId, String promptId, String text) {
        JsonNode lesson = attemptLesson(userId, contentId, attemptId);
        ensureAttemptOpen(attemptId);
        Boolean listeningComplete = db.queryForObject("SELECT EXISTS(SELECT 1 FROM learning_submission WHERE attempt_id=? AND kind='listening')", Boolean.class, attemptId);
        if (!Boolean.TRUE.equals(listeningComplete)) throw validation("Nộp bài nghe trước khi lưu nháp viết.");
        if (!containsId(lesson.path("writing"), "prompt_id", promptId)) throw validation("Không tìm thấy tình huống viết trong bài học.");
        if (text == null || text.length() > 4096) throw validation("Câu trả lời viết không hợp lệ.");
        saveDraft(attemptId, "writing", promptId, json.valueToTree(Map.of("text", text)));
        Map<String, Object> result = new LinkedHashMap<>(); result.put("attempt_id", attemptId.toString());
        result.put("prompt_id", promptId); result.put("saved", true);
        result.put("dictionary_warning", languageHints.warning(text, lesson.path("vocabulary")));
        return result;
    }

    @Transactional
    public Map<String, Object> completeAudio(UUID userId, UUID contentId, UUID attemptId, String audioAssetId, long playedMs) {
        JsonNode lesson = attemptLesson(userId, contentId, attemptId);
        ensureAttemptOpen(attemptId);
        JsonNode listening = lesson.path("listening");
        if (!vocabularyComplete(attemptId, lesson)) throw validation("Hoàn thành phần từ vựng trước khi chuyển sang nghe.");
        String expectedAsset = listening.path("audio_asset_id").asString("");
        long durationMs = audioDuration(lesson, expectedAsset);
        if (expectedAsset.isBlank() || !expectedAsset.equals(audioAssetId)) throw validation("Mã audio không thuộc bài học.");
        if (durationMs <= 0) throw new ApiFailure("LESSON_CONTENT_INCOMPLETE", HttpStatus.CONFLICT,
                "Bài học chưa có thời lượng audio được duyệt.");
        if (playedMs < durationMs) throw validation("Chỉ xác nhận hoàn thành khi audio đã phát hết.");
        db.update("INSERT INTO learning_audio_completion(attempt_id,audio_asset_id,reported_played_ms) VALUES (?,?,?) "
                        + "ON CONFLICT(attempt_id) DO UPDATE SET audio_asset_id=EXCLUDED.audio_asset_id, "
                        + "reported_played_ms=GREATEST(learning_audio_completion.reported_played_ms,EXCLUDED.reported_played_ms)",
                attemptId, audioAssetId, playedMs);
        db.update("UPDATE learning_attempt SET current_step=CASE WHEN current_step IN ('vocabulary','listening') "
                + "THEN 'listening' ELSE current_step END WHERE attempt_id=?", attemptId);
        return Map.of("attempt_id", attemptId.toString(), "audio_asset_id", audioAssetId,
                "completed", true, "reported_played_ms", playedMs);
    }

    @Transactional
    public JsonNode submitListening(UUID userId, UUID contentId, UUID attemptId, UUID key, JsonNode request) {
        JsonNode lesson = attemptLesson(userId, contentId, attemptId);
        String requestText = request.toString();
        String hash = TokenCodec.sha256(requestText);
        JsonNode previous = replay(attemptId, "listening", key, hash);
        if (previous != null) return previous;
        lockAttempt(attemptId);
        previous = replay(attemptId, "listening", key, hash);
        if (previous != null) return previous;
        if (!vocabularyComplete(attemptId, lesson)) throw validation("Hoàn thành phần từ vựng trước khi nộp bài nghe.");
        ensureAttemptOpen(attemptId);
        JsonNode questions = lesson.path("listening").path("questions");
        JsonNode answers = request;
        if (!questions.isArray() || questions.isEmpty() || !answers.isArray() || answers.size() != questions.size())
            throw validation("Vui lòng trả lời đầy đủ câu hỏi nghe.");
        Map<String, String> byQuestion = new LinkedHashMap<>();
        for (JsonNode answer : answers) {
            String qid = answer.path("question_id").asString("");
            String value = answer.path("answer").asString("").trim();
            if (qid.isBlank() || value.isBlank() || byQuestion.putIfAbsent(qid, value) != null)
                throw validation("Câu trả lời không hợp lệ hoặc bị trùng.");
        }
        List<Map<String, Object>> results = new ArrayList<>();
        int correct = 0;
        for (JsonNode question : questions) {
            String qid = question.path("question_id").asString("");
            String answer = byQuestion.get(qid);
            if (answer == null) throw validation("Vui lòng trả lời đầy đủ câu hỏi nghe.");
            Set<String> accepted = new HashSet<>();
            accepted.add(normalize(question.path("correct_answer").asString("")));
            JsonNode variants = question.path("accepted_answers");
            if (variants.isArray()) variants.forEach(v -> accepted.add(normalize(v.asString(""))));
            boolean isCorrect = accepted.contains(normalize(answer));
            if (isCorrect) correct++;
            results.add(Map.of("question_id", qid, "answer", answer, "correct", isCorrect,
                    "correct_answer", question.path("correct_answer").asString(""),
                    "explanation", question.path("explanation").asString("")));
        }
        Map<String, Object> response = new LinkedHashMap<>();
        int submissionNumber = db.queryForObject("SELECT count(*) + 1 FROM learning_submission WHERE attempt_id=? AND kind='listening'",
                Integer.class, attemptId);
        response.put("attempt_id", attemptId.toString());
        response.put("submission_number", submissionNumber);
        response.put("is_practice", submissionNumber > 1);
        response.put("correct", correct);
        response.put("total", questions.size());
        response.put("accuracy", Math.round(correct * 10000.0 / questions.size()) / 100.0);
        response.put("results", results);
        response.put("transcript", lesson.path("listening").path("transcript").asString(""));
        response.put("current_step", "writing");
        JsonNode stored = json.valueToTree(response);
        saveSubmission(attemptId, "listening", key, hash, request, stored);
        db.update("UPDATE learning_attempt SET current_step='writing' WHERE attempt_id=? AND status='in_progress'", attemptId);
        return stored;
    }

    @Transactional
    public JsonNode submitWriting(UUID userId, UUID contentId, UUID attemptId, UUID key, JsonNode request,
            String requestedZone, Long requestedOffsetSeconds) {
        JsonNode lesson = attemptLesson(userId, contentId, attemptId);
        String hash = TokenCodec.sha256(request.toString());
        JsonNode previous = replay(attemptId, "writing", key, hash);
        if (previous != null) return previous;
        lockAttempt(attemptId);
        previous = replay(attemptId, "writing", key, hash);
        if (previous != null) return previous;
        Boolean alreadySubmitted = db.queryForObject("SELECT EXISTS(SELECT 1 FROM learning_submission WHERE attempt_id=? AND kind='writing')", Boolean.class, attemptId);
        if (Boolean.TRUE.equals(alreadySubmitted)) throw new ApiFailure("SUBMISSION_ALREADY_COMPLETED", HttpStatus.CONFLICT,
                "Bài viết đã được nộp cho lượt học này.");
        Boolean listeningComplete = db.queryForObject("SELECT EXISTS(SELECT 1 FROM learning_submission WHERE attempt_id=? AND kind='listening')", Boolean.class, attemptId);
        if (!Boolean.TRUE.equals(listeningComplete)) throw validation("Nộp bài nghe trước khi chuyển sang viết.");
        JsonNode prompts = lesson.path("writing");
        JsonNode answers = request;
        if (!prompts.isArray() || prompts.isEmpty() || !answers.isArray() || answers.size() != prompts.size())
            throw validation("Vui lòng nộp câu trả lời cho đầy đủ tình huống viết.");
        Map<String, String> textByPrompt = new LinkedHashMap<>();
        Set<String> normalizedSentences = new HashSet<>();
        for (JsonNode answer : answers) {
            String promptId = answer.path("prompt_id").asString("");
            String text = answer.path("text").asString("").trim();
            if (promptId.isBlank() || text.isBlank() || text.length() > 4096 || textByPrompt.putIfAbsent(promptId, text) != null)
                throw validation("Câu trả lời viết không hợp lệ.");
            validateSentence(text);
            if (!normalizedSentences.add(normalize(text))) throw validation("Không dùng cùng một câu ở nhiều ô viết.");
        }
        for (JsonNode prompt : prompts) if (!textByPrompt.containsKey(prompt.path("prompt_id").asString("")))
            throw validation("Vui lòng trả lời đầy đủ các tình huống viết.");
        List<Map<String, Object>> saved = new ArrayList<>();
        for (JsonNode prompt : prompts) {
            String promptId = prompt.path("prompt_id").asString();
            String answer = textByPrompt.get(promptId);
            String target = prompt.path("accepted_forms").isArray() && !prompt.path("accepted_forms").isEmpty()
                    ? prompt.path("accepted_forms").get(0).asString("") : "";
            boolean included = target.isBlank() || answer.toLowerCase(java.util.Locale.ROOT).contains(target.toLowerCase(java.util.Locale.ROOT));
            saved.add(Map.of("prompt_id", promptId, "text", answer,
                    "missing_target", included ? List.of() : List.of(target),
                    "dictionary_warning", languageHints.warning(answer, lesson.path("vocabulary"))));
        }
        int completedRows = db.update("UPDATE learning_attempt SET status='completed',current_step='completed',completed_at=now() "
                + "WHERE attempt_id=? AND status='in_progress'", attemptId);
        if (completedRows != 1) throw new ApiFailure("ATTEMPT_ALREADY_COMPLETED", HttpStatus.CONFLICT,
                "Lượt học này đã hoàn thành.");
        ActivityClock clock = completionClock(userId, attemptId, requestedZone, requestedOffsetSeconds);
        Map<String, Object> awardedPoints = progress.recordLessonCompletion(userId, attemptId, lesson, clock);
        if (!Boolean.TRUE.equals(awardedPoints.get("lesson_already_awarded"))) {
            createReviewMilestones(attemptId, clock);
        }
        Map<String, Object> response = new LinkedHashMap<>(); response.put("attempt_id", attemptId.toString());
        response.put("submitted", true); response.put("completed", true); response.put("feedback_status", "queued");
        response.put("answers", saved); response.put("points", awardedPoints);
        JsonNode stored = json.valueToTree(response);
        saveSubmission(attemptId, "writing", key, hash, request, stored);
        createInitialFeedbackJob(userId, attemptId, prompts, textByPrompt);
        return stored;
    }

    private void createInitialFeedbackJob(UUID userId, UUID attemptId, JsonNode prompts, Map<String, String> textByPrompt) {
        List<Map<String, Object>> input = new ArrayList<>();
        for (JsonNode prompt : prompts) {
            String promptId = prompt.path("prompt_id").asString("");
            List<String> forms = stringValues(prompt.path("accepted_forms"));
            input.add(Map.of("prompt_id", promptId, "version", 1, "prompt", prompt.toString(),
                    "accepted_forms", forms, "text", textByPrompt.get(promptId)));
            db.update("INSERT INTO writing_feedback_revision(attempt_id,prompt_id,version,learner_text) VALUES (?,?,1,?)",
                    attemptId, promptId, textByPrompt.get(promptId));
        }
        db.update("INSERT INTO writing_feedback_job(attempt_id,job_kind,version,request_body) VALUES (?,'initial',1,?::jsonb)",
                attemptId, json.valueToTree(input).toString());
    }

    private ActivityClock completionClock(UUID userId, UUID attemptId, String requestedZone, Long requestedOffsetSeconds) {
        ZoneId zone = resolveLearnerZone(userId, requestedZone, requestedOffsetSeconds);
        Timestamp completedTimestamp = db.queryForObject("SELECT completed_at FROM learning_attempt WHERE attempt_id=?", Timestamp.class, attemptId);
        Instant completedAt = completedTimestamp.toInstant();
        ZonedDateTime completion = completedAt.atZone(zone);
        ZoneOffset offset = completion.getOffset();
        int offsetSeconds = offset.getTotalSeconds();
        LocalDate completionDate = completion.toLocalDate();
        db.update("INSERT INTO learner_timezone_preference(user_id,timezone_id,utc_offset_seconds) VALUES (?,?,?) "
                        + "ON CONFLICT(user_id) DO UPDATE SET timezone_id=EXCLUDED.timezone_id, "
                        + "utc_offset_seconds=EXCLUDED.utc_offset_seconds,updated_at=now()",
                userId, zone.getId(), offsetSeconds);
        return new ActivityClock(zone.getId(), offsetSeconds, completionDate, completedAt);
    }

    private void createReviewMilestones(UUID attemptId, ActivityClock clock) {
        for (int day : new int[] {1, 3, 7}) {
            db.update("INSERT INTO review_milestone(source_attempt_id,milestone_day,timezone_snapshot,utc_offset_seconds,due_local_date) "
                            + "VALUES (?,?,?,?,?) ON CONFLICT(source_attempt_id,milestone_day) DO NOTHING",
                    attemptId, day, clock.timezoneId(), clock.utcOffsetSeconds(), clock.localDate().plusDays(day));
        }
    }

    private ZoneId resolveLearnerZone(UUID userId, String requestedZone, Long requestedOffsetSeconds) {
        List<String> saved = db.query("SELECT timezone_id FROM learner_timezone_preference WHERE user_id=?",
                (rs, row) -> rs.getString(1), userId);
        String lastValidZone = saved.isEmpty() ? null : saved.getFirst();
        if (requestedZone != null && !requestedZone.isBlank()) {
            try {
                ZoneId zone = ZoneId.of(requestedZone);
                int actual = ZonedDateTime.now(zone).getOffset().getTotalSeconds();
                if (actual >= -43200 && actual <= 50400 && requestedOffsetSeconds != null && requestedOffsetSeconds == actual) {
                    if (lastValidZone != null && !lastValidZone.equals(zone.getId())) {
                        List<String> recent = new ArrayList<>(db.query("SELECT DISTINCT timezone_id FROM learner_timezone_change WHERE user_id=? "
                                        + "AND validation_flag=false AND changed_at>=now()-interval '7 days'",
                                (rs, row) -> rs.getString(1), userId));
                        if (!recent.contains(lastValidZone)) recent.add(lastValidZone);
                        recent.add(zone.getId());
                        boolean flagged = recent.stream().distinct().count() > 2;
                        db.update("INSERT INTO learner_timezone_change(user_id,timezone_id,utc_offset_seconds,validation_flag,flag_reason) "
                                        + "VALUES (?,?,?,?,?)", userId, zone.getId(), actual, flagged,
                                flagged ? "MORE_THAN_TWO_ZONES_IN_SEVEN_DAYS" : null);
                    }
                    return zone;
                }
            } catch (DateTimeException ignored) { }
        }
        long reportedOffset = requestedOffsetSeconds == null || requestedOffsetSeconds < -43200 || requestedOffsetSeconds > 50400
                ? 0 : requestedOffsetSeconds;
        String reportedZone = requestedZone == null || requestedZone.isBlank() ? "missing" : requestedZone.substring(0, Math.min(64, requestedZone.length()));
        db.update("INSERT INTO learner_timezone_change(user_id,timezone_id,utc_offset_seconds,validation_flag,flag_reason) "
                        + "VALUES (?,?,?,true,?)", userId, reportedZone, reportedOffset, "INVALID_OR_MISMATCHED_TIMEZONE");
        if (lastValidZone != null) {
            try { return ZoneId.of(lastValidZone); }
            catch (DateTimeException ignored) { }
        }
        return ZoneId.of("Asia/Ho_Chi_Minh");
    }

    private static List<String> stringValues(JsonNode values) {
        List<String> result = new ArrayList<>();
        if (values != null && values.isArray()) values.forEach(value -> {
            if (value.isTextual() && !value.asString().isBlank()) result.add(value.asString());
        });
        return result;
    }

    public List<Map<String, Object>> history(UUID userId, int page, int size) {
        return db.query("SELECT la.attempt_id,la.content_id,lc.title,lc.band_id,la.lesson_version,la.status,la.current_step,la.started_at,la.completed_at, "
                        + "COALESCE((SELECT s.response_body->>'accuracy' FROM learning_submission s WHERE s.attempt_id=la.attempt_id AND s.kind='listening' ORDER BY s.created_at LIMIT 1),'') AS first_listening_accuracy, "
                        + "COALESCE((SELECT s.response_body->>'accuracy' FROM learning_submission s WHERE s.attempt_id=la.attempt_id AND s.kind='listening' ORDER BY (s.response_body->>'accuracy')::numeric DESC,s.created_at LIMIT 1),'') AS best_listening_accuracy, "
                        + "COALESCE((SELECT s.response_body->>'feedback_status' FROM learning_submission s WHERE s.attempt_id=la.attempt_id AND s.kind='writing' LIMIT 1),'') AS writing_feedback_status "
                        + "FROM learning_attempt la JOIN lesson_content lc ON lc.content_id=la.content_id "
                        + "WHERE la.user_id=? ORDER BY la.started_at DESC,la.attempt_id DESC LIMIT ? OFFSET ?",
                (rs, n) -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("attempt_id", rs.getObject("attempt_id").toString());
                    item.put("content_id", rs.getObject("content_id").toString());
                    item.put("title", rs.getString("title"));
                    item.put("band_id", rs.getString("band_id") == null ? "" : rs.getString("band_id"));
                    item.put("lesson_version", rs.getInt("lesson_version"));
                    item.put("status", rs.getString("status"));
                    item.put("current_step", rs.getString("current_step"));
                    item.put("started_at", rs.getTimestamp("started_at").toInstant().toString());
                    item.put("completed_at", rs.getTimestamp("completed_at") == null ? "" : rs.getTimestamp("completed_at").toInstant().toString());
                    item.put("first_listening_accuracy", rs.getString("first_listening_accuracy"));
                    item.put("best_listening_accuracy", rs.getString("best_listening_accuracy"));
                    item.put("writing_feedback_status", rs.getString("writing_feedback_status"));
                    return item;
                },
                userId, size, (long) page * size);
    }

    public int historyCount(UUID userId) {
        return db.queryForObject("SELECT count(*) FROM learning_attempt WHERE user_id=?", Integer.class, userId);
    }

    private void saveSubmission(UUID attempt, String kind, UUID key, String hash, JsonNode request, JsonNode response) {
        db.update("INSERT INTO learning_submission(attempt_id,kind,idempotency_key,body_sha256,request_body,response_body) "
                        + "VALUES (?,?,?, ?,?::jsonb,?::jsonb)", attempt, kind, key, hash, request.toString(), response.toString());
    }

    private void saveDraft(UUID attempt, String kind, String itemId, JsonNode answer) {
        db.update("INSERT INTO learning_answer_draft(attempt_id,activity_kind,item_id,answer) VALUES (?,?,?,?::jsonb) "
                        + "ON CONFLICT(attempt_id,activity_kind,item_id) DO UPDATE SET answer=EXCLUDED.answer,updated_at=now()",
                attempt, kind, itemId, answer.toString());
    }

    private List<Map<String, Object>> drafts(UUID attempt, String kind) {
        return db.query("SELECT item_id,answer::text,updated_at FROM learning_answer_draft "
                        + "WHERE attempt_id=? AND activity_kind=? ORDER BY item_id",
                (rs, n) -> Map.of("item_id", rs.getString("item_id"), "answer", read(rs.getString("answer")),
                        "updated_at", rs.getTimestamp("updated_at").toInstant().toString()), attempt, kind);
    }

    private List<Map<String, Object>> writingDrafts(UUID attempt, JsonNode lesson) {
        return db.query("SELECT item_id,answer::text,updated_at FROM learning_answer_draft "
                        + "WHERE attempt_id=? AND activity_kind='writing' ORDER BY item_id", (rs, row) -> {
                    JsonNode answer = read(rs.getString("answer"));
                    Map<String, Object> draft = new LinkedHashMap<>(); draft.put("item_id", rs.getString("item_id"));
                    draft.put("answer", answer); draft.put("updated_at", rs.getTimestamp("updated_at").toInstant().toString());
                    draft.put("dictionary_warning", languageHints.warning(answer.path("text").asString(""), lesson.path("vocabulary")));
                    return draft;
                }, attempt);
    }

    private void lockAttempt(UUID attempt) {
        db.queryForObject("SELECT attempt_id FROM learning_attempt WHERE attempt_id=? FOR UPDATE", UUID.class, attempt);
    }

    private void ensureAttemptOpen(UUID attempt) {
        Boolean open = db.queryForObject("SELECT EXISTS(SELECT 1 FROM learning_attempt WHERE attempt_id=? AND status='in_progress')", Boolean.class, attempt);
        if (!Boolean.TRUE.equals(open)) throw new ApiFailure("ATTEMPT_ALREADY_COMPLETED", HttpStatus.CONFLICT,
                "Lượt học đã hoàn thành.");
    }

    private JsonNode replay(UUID attempt, String kind, UUID key, String hash) {
        List<Map<String, Object>> rows = db.query("SELECT body_sha256,response_body::text FROM learning_submission WHERE attempt_id=? AND kind=? AND idempotency_key=?",
                (rs, n) -> Map.of("hash", rs.getString(1).trim(), "response", rs.getString(2)), attempt, kind, key);
        if (rows.isEmpty()) return null;
        if (!rows.getFirst().get("hash").equals(hash)) throw new ApiFailure("IDEMPOTENCY_KEY_REUSED", HttpStatus.CONFLICT,
                "Idempotency key đã được dùng với nội dung khác.");
        return read((String) rows.getFirst().get("response"));
    }

    private Map<String, Object> progress(UUID attempt, JsonNode lesson) {
        int total = lesson.path("vocabulary").size();
        int seen = db.queryForObject("SELECT count(*) FROM learning_vocabulary_progress WHERE attempt_id=?", Integer.class, attempt);
        boolean audio = Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM learning_audio_completion WHERE attempt_id=?)", Boolean.class, attempt));
        boolean listening = Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM learning_submission WHERE attempt_id=? AND kind='listening')", Boolean.class, attempt));
        boolean writing = Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM learning_submission WHERE attempt_id=? AND kind='writing')", Boolean.class, attempt));
        return Map.of("vocabulary_seen", seen, "vocabulary_total", total, "vocabulary_completed", total > 0 && seen == total,
                "audio_completed", audio, "listening_completed", listening, "writing_completed", writing);
    }

    private boolean vocabularyComplete(UUID attempt, JsonNode lesson) {
        int total = lesson.path("vocabulary").size();
        int seen = db.queryForObject("SELECT count(*) FROM learning_vocabulary_progress WHERE attempt_id=?", Integer.class, attempt);
        return total > 0 && seen == total;
    }

    static JsonNode learnerLesson(JsonNode source) {
        var copy = source.deepCopy();
        if (copy instanceof tools.jackson.databind.node.ObjectNode object) {
            JsonNode listening = object.path("listening");
            if (listening instanceof tools.jackson.databind.node.ObjectNode listen) {
                listen.remove("transcript");
                JsonNode questions = listen.path("questions");
                if (questions.isArray()) questions.forEach(q -> {
                    if (q instanceof tools.jackson.databind.node.ObjectNode question) {
                        question.remove(List.of("correct_answer", "accepted_answers", "explanation"));
                    }
                });
            }
        }
        return copy;
    }

    private JsonNode attemptLesson(UUID userId, UUID contentId, UUID attemptId) {
        ensureAttemptOwner(userId, contentId, attemptId);
        String status = db.queryForObject("SELECT status FROM lesson_content WHERE content_id=? FOR SHARE",
                String.class, contentId);
        if ("revoked".equals(status)) throw new ApiFailure("LESSON_VERSION_REVOKED", HttpStatus.GONE,
                "Phiên bản bài học này đã bị thu hồi.");
        String payload = db.queryForObject("SELECT lesson_snapshot::text FROM learning_attempt "
                + "WHERE user_id=? AND content_id=? AND attempt_id=?", String.class, userId, contentId, attemptId);
        return read(payload);
    }

    private void ensurePublished(UUID contentId) {
        Boolean exists = db.queryForObject("SELECT EXISTS(SELECT 1 FROM lesson_content WHERE content_id=? AND status='published')", Boolean.class, contentId);
        if (!Boolean.TRUE.equals(exists)) throw notFound();
    }

    private void ensureAttemptOwner(UUID userId, UUID contentId, UUID attemptId) {
        Boolean exists = db.queryForObject("SELECT EXISTS(SELECT 1 FROM learning_attempt la "
                + "WHERE la.user_id=? AND la.content_id=? AND la.attempt_id=?)",
                Boolean.class, userId, contentId, attemptId);
        if (!Boolean.TRUE.equals(exists)) throw notFound();
    }

    private static boolean containsId(JsonNode array, String field, String expected) {
        if (!array.isArray()) return false;
        for (JsonNode value : array) if (value.path(field).asString("").equals(expected)) return true;
        return false;
    }

    private static long audioDuration(JsonNode lesson, String assetId) {
        JsonNode assets = lesson.path("audio_assets");
        if (!assets.isArray()) return 0;
        for (JsonNode asset : assets) if (asset.path("asset_id").asString("").equals(assetId))
            return Math.max(0, (long) (asset.path("duration_seconds").asDouble(0) * 1000));
        return 0;
    }

    private static void validateSentence(String sentence) {
        String[] latin = sentence.split("[^A-Za-z]+");
        List<String> words = new ArrayList<>();
        for (String token : latin) if (!token.isBlank()) words.add(token.toLowerCase(java.util.Locale.ROOT));
        if (words.size() < 3 || new HashSet<>(words).size() < 2) throw validation("Mỗi câu cần ít nhất 3 từ tiếng Anh và 2 từ khác nhau.");
        Map<String, Integer> counts = new LinkedHashMap<>();
        words.forEach(word -> counts.merge(word, 1, Integer::sum));
        if (words.size() >= 4 && counts.values().stream().anyMatch(count -> count * 2 > words.size()))
            throw validation("Câu có vẻ lặp từ quá nhiều; vui lòng viết lại.");
        if (words.stream().anyMatch(word -> word.matches("(.)\\1{3,}"))) throw validation("Câu chứa chuỗi ký tự lặp không hợp lệ.");
    }

    private static String normalize(String value) { return value == null ? "" : value.trim().replaceAll("\\s+", " ").toLowerCase(java.util.Locale.ROOT); }
    private JsonNode read(String value) { try { return json.readTree(value); } catch (Exception e) { throw new IllegalStateException("Invalid lesson JSON", e); } }
    private static ApiFailure notFound() { return new ApiFailure("LESSON_NOT_FOUND", HttpStatus.NOT_FOUND, "Không tìm thấy bài học."); }
    private static ApiFailure validation(String message) { return new ApiFailure("VALIDATION_ERROR", HttpStatus.BAD_REQUEST, message); }
}
