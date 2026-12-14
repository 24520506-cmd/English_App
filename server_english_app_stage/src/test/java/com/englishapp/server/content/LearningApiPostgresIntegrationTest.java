package com.englishapp.server.content;

import com.jayway.jsonpath.JsonPath;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.ByteArrayInputStream;
import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "TEST_DATABASE_URL", matches = ".+")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class LearningApiPostgresIntegrationTest {
    private static final UUID LESSON_ID = UUID.fromString("77777777-7777-4777-8777-777777777777");
    private static final Path TEST_MEDIA = Path.of("target", "review-qa-media").toAbsolutePath();

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("app.content.data-dir", TEST_MEDIA::toString);
        registry.add("spring.datasource.url", () -> System.getenv("TEST_DATABASE_URL"));
        registry.add("spring.datasource.username", () -> System.getenv().getOrDefault("TEST_DATABASE_USER", "english_app"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("TEST_DATABASE_PASSWORD", ""));
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired PasswordEncoder passwords;
    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach void seedPublishedLesson() {
        db.update("DELETE FROM learning_attempt WHERE content_id=?", LESSON_ID);
        db.update("DELETE FROM lesson_content WHERE content_id=?", LESSON_ID);
        db.update("INSERT INTO lesson_content(content_id,source_key,lesson_id,version,title,band,band_id,topic,topic_id,status,payload,payload_checksum_sha256) " +
                "VALUES (?,?,'learning-fixture',1,'Learning fixture','7.0-7.5','7_0_7_5','Feelings','feelings','published',?::jsonb,?)",
                LESSON_ID, "integration/learning-fixture.json", fixture(), "a".repeat(64));
    }

    private String fixture() {
        return "{\"lesson_id\":\"learning-fixture\",\"version\":1,\"title\":\"Learning fixture\",\"status\":\"published\","
                + "\"vocabulary\":[{\"item_id\":\"v1\",\"headword\":\"empathy\",\"description_vi\":\"Đồng cảm\"},"
                + "{\"item_id\":\"v2\",\"headword\":\"support\"},{\"item_id\":\"v3\",\"headword\":\"pressure\"},"
                + "{\"item_id\":\"v4\",\"headword\":\"balance\"},{\"item_id\":\"v5\",\"headword\":\"reflect\"}],"
                + "\"listening\":{\"audio_asset_id\":\"a1\",\"transcript\":\"secret transcript\",\"questions\":[{\"question_id\":\"q1\",\"type\":\"multiple_choice\",\"question\":\"Q?\",\"options\":[\"yes\",\"no\"],\"correct_answer\":\"yes\",\"explanation\":\"because\"}]},"
                + "\"writing\":[{\"prompt_id\":\"p1\",\"target_item_id\":\"v1\",\"accepted_forms\":[\"empathy\"],\"context\":\"Help a friend\",\"instruction\":\"Write a sentence\"},"
                + "{\"prompt_id\":\"p2\",\"target_item_id\":\"v2\",\"accepted_forms\":[\"support\"],\"context\":\"Offer help\",\"instruction\":\"Write a sentence\"}],"
                + "\"audio_assets\":[{\"asset_id\":\"a1\",\"duration_seconds\":10}]}";
    }

    private HttpResponse<String> request(String method, String path, String token, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1" + path))
                .header("Content-Type", "application/json");
        if (token != null) builder.header("Authorization", "Bearer " + token);
        builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String learnerToken() throws Exception {
        String username = "l" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        HttpResponse<String> registered = request("POST", "/users", null,
                "{\"username\":\"" + username + "\",\"password\":\"Password123!\"}");
        assertEquals(201, registered.statusCode(), registered.body());
        HttpResponse<String> login = request("POST", "/auth/login", null,
                "{\"username\":\"" + username + "\",\"password\":\"Password123!\",\"device_label\":\"learning-test\",\"platform\":\"android\"}");
        return JsonPath.read(login.body(), "$.access_token");
    }

    private String adminToken() throws Exception {
        String username = "a" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        db.update("INSERT INTO app_user(user_id,username,password_hash,role) VALUES (?,?,?,'admin')",
                UUID.randomUUID(), username, passwords.encode("Password123!"));
        HttpResponse<String> login = request("POST", "/auth/login", null,
                "{\"username\":\"" + username + "\",\"password\":\"Password123!\",\"device_label\":\"role-test\",\"platform\":\"android\"}");
        assertEquals(200, login.statusCode(), login.body());
        return JsonPath.read(login.body(), "$.access_token");
    }

    @Test void legacyAdminProgressAliasStillRequiresAdminRole() throws Exception {
        String learner = learnerToken();
        for (String path : new String[] {"/admin/progress/name-reports", "/admin/public-names/name-reports"}) {
            var unauthenticated = request("GET", path, null, null);
            assertEquals(401, unauthenticated.statusCode(), path + ": " + unauthenticated.body());

            var learnerRequest = request("GET", path, learner, null);
            assertEquals(403, learnerRequest.statusCode(), path + ": " + learnerRequest.body());
        }
    }

    @Test void publishedLessonRoutesRequireLearnerRole() throws Exception {
        String learner = learnerToken();
        assertEquals(401, request("GET", "/lessons", null, null).statusCode());
        assertEquals(200, request("GET", "/lessons", learner, null).statusCode());
        assertEquals(403, request("GET", "/lessons", adminToken(), null).statusCode());
    }

    private void completeVocabulary(String token, String attemptId) throws Exception {
        for (String item : new String[] {"v1", "v2", "v3", "v4", "v5"}) {
            HttpResponse<String> response = request("PUT", "/me/lessons/" + LESSON_ID + "/attempts/" + attemptId + "/vocabulary/" + item,
                    token, "{\"seen\":true}");
            assertEquals(200, response.statusCode(), response.body());
        }
    }

    @Test void rankingAndReportsUseRegistrationUsername() throws Exception {
        String token = learnerToken();
        String profile = request("GET", "/me", token, null).body();
        String username = JsonPath.read(profile, "$.username");
        UUID userId = UUID.fromString(JsonPath.read(profile, "$.user_id"));
        var attempt = request("POST", "/me/lessons/" + LESSON_ID + "/attempts", token, "{}");
        UUID attemptId = UUID.fromString(JsonPath.read(attempt.body(), "$.attempt_id"));
        db.update("UPDATE app_user SET display_name='Private profile name' WHERE user_id=?", userId);
        db.update("UPDATE public_ranking_profile SET display_name='Old ranking name' WHERE user_id=?", userId);
        db.update("""
                INSERT INTO activity_point_ledger(user_id,event_type,lesson_id,source_attempt_id,
                    local_date,timezone_id,utc_offset_seconds,awarded_at,base_points,awarded_points,capped_points)
                VALUES (?,'lesson_completed','learning-fixture',?,CURRENT_DATE,'Asia/Ho_Chi_Minh',25200,now(),32,32,0)
                """, userId, attemptId);

        var ranking = request("GET", "/me/ranking?period=all_time", token, null);
        assertEquals(200, ranking.statusCode(), ranking.body());
        assertEquals(java.util.List.of(username), JsonPath.read(ranking.body(), "$.items[?(@.is_me == true)].name"));
        UUID publicId = db.queryForObject("SELECT profile_id FROM public_ranking_profile WHERE user_id=?", UUID.class, userId);
        String reportBody = "{\"public_profile_id\":\"" + publicId + "\",\"reason\":\"other\"}";
        var report = request("POST", "/me/public-name/reports", learnerToken(), reportBody);
        assertEquals(200, report.statusCode(), report.body());
        UUID reportId = UUID.fromString(JsonPath.read(report.body(), "$.report_id"));
        assertEquals(username, db.queryForObject("SELECT reported_name FROM public_name_report WHERE report_id=?",
            String.class, reportId));
    }

    @Test void dueReviewCanBeOpenedSavedAndSubmitted() throws Exception {
        Files.createDirectories(TEST_MEDIA);
        var format = new AudioFormat(8000, 16, 1, true, false);
        try (var wav = new AudioInputStream(new ByteArrayInputStream(new byte[160000]), format, 80000)) {
            AudioSystem.write(wav, AudioFileFormat.Type.WAVE, TEST_MEDIA.resolve("review-qa.wav").toFile());
        }
        String token = learnerToken();
        db.update("UPDATE lesson_content SET audio_relative_path='review-qa.wav' WHERE content_id=?", LESSON_ID);
        var started = request("POST", "/me/lessons/" + LESSON_ID + "/attempts", token, "{}");
        assertEquals(201, started.statusCode(), started.body());
        String sourceId = JsonPath.read(started.body(), "$.attempt_id");
        String attempt = "/me/lessons/" + LESSON_ID + "/attempts/" + sourceId;
        completeVocabulary(token, sourceId);
        var listened = request("POST", attempt + "/listening/submissions", token,
            """
            {"idempotency_key":"%s","answers":[{"question_id":"q1","answer":"yes"}]}
            """.formatted(UUID.randomUUID()));
        assertEquals(200, listened.statusCode(), listened.body());
        var written = request("POST", attempt + "/writing/submissions", token,
            """
            {"idempotency_key":"%s","answers":[{"prompt_id":"p1","text":"I show empathy today."},
                {"prompt_id":"p2","text":"I will support my friend."}]}
            """.formatted(UUID.randomUUID()));
        assertEquals(200, written.statusCode(), written.body());

        assertEquals(1, db.update("""
            UPDATE review_milestone SET due_local_date=(now() AT TIME ZONE timezone_snapshot)::date
            WHERE source_attempt_id=? AND milestone_day=1
            """, UUID.fromString(sourceId)));
        var milestones = request("GET", "/me/reviews", token, null);
        assertEquals(200, milestones.statusCode(), milestones.body());
        assertEquals(java.util.List.of("due_today"), JsonPath.read(milestones.body(), "$.items[?(@.milestone_day == 1)].status"));
        String openPath = "/me/reviews/" + sourceId;
        var opened = request("POST", openPath, token, null);
        assertEquals(200, opened.statusCode(), opened.body());
        String reviewId = JsonPath.read(opened.body(), "$.review_attempt_id");
        var resumed = request("POST", openPath, token, null);
        assertEquals(reviewId, JsonPath.read(resumed.body(), "$.review_attempt_id"));

        String review = "/me/reviews/attempts/" + reviewId;
        var audio = request("GET", review + "/audio", token, null);
        assertEquals(200, audio.statusCode(), audio.body());
        assertTrue(audio.body().startsWith("RIFF"));
        var draft = request("PUT", review + "/drafts/listening/q1", token, "{\"answer\":\"yes\"}");
        assertEquals(200, draft.statusCode(), draft.body());
        var snapshot = request("GET", review, token, null);
        assertEquals(200, snapshot.statusCode(), snapshot.body());
        assertEquals(java.util.List.of("yes"), JsonPath.read(snapshot.body(), "$.drafts[*].answer"));
        String submission = """
            {"idempotency_key":"%s","vocabulary":[{"item_id":"v1","seen":true},{"item_id":"v2","seen":true},
            {"item_id":"v3","seen":true},{"item_id":"v4","seen":true},{"item_id":"v5","seen":true}]}
            """.formatted(UUID.randomUUID());
        var incomplete = request("POST", review + "/submissions", token,
                "{\"idempotency_key\":\"" + UUID.randomUUID() + "\",\"vocabulary\":[]}");
        assertEquals(400, incomplete.statusCode(), incomplete.body());
        var submitted = request("POST", review + "/submissions", token, submission);
        assertEquals(200, submitted.statusCode(), submitted.body());
        assertEquals(5, ((Number) JsonPath.read(submitted.body(), "$.vocabulary_reviewed")).intValue());
        assertEquals(Boolean.TRUE, JsonPath.read(submitted.body(), "$.milestone_completed"));
        assertEquals(2, ((Number) JsonPath.read(submitted.body(), "$.points_awarded")).intValue());
        var replay = request("POST", review + "/submissions", token, submission);
        assertEquals(200, replay.statusCode(), replay.body());
        assertEquals((Object) JsonPath.parse(submitted.body()).json(), (Object) JsonPath.parse(replay.body()).json());
        var history = request("GET", "/me/review-history", token, null);
        assertEquals(200, history.statusCode(), history.body());
        assertEquals(java.util.List.of(reviewId), JsonPath.read(history.body(), "$.items[*].review_attempt_id"));
        String laterId = JsonPath.read(request("POST", openPath, token, null).body(), "$.review_attempt_id");
        String legacy = submission.strip().replaceFirst("}\\s*$", """
            ,"listening":[{"question_id":"q1","answer":"yes"}],"audio_asset_id":"a1","played_ms":10000,
            "writing_text":"I show empathy and support my friend."}
            """);
        var later = request("POST", "/me/reviews/attempts/" + laterId + "/submissions", token, legacy);
        assertEquals(200, later.statusCode(), later.body());
        assertEquals(0, ((Number) JsonPath.read(later.body(), "$.points_awarded")).intValue());
        assertEquals(1, ((Number) JsonPath.read(later.body(), "$.correct")).intValue());
    }

    @Test void attemptIsUserScopedResumableAndHidesListeningAnswersUntilSubmission() throws Exception {
        String token = learnerToken();
        HttpResponse<String> publicDetail = request("GET", "/lessons/" + LESSON_ID, token, null);
        assertEquals(200, publicDetail.statusCode(), publicDetail.body());
        assertFalse(publicDetail.body().contains("correct_answer"));
        assertFalse(publicDetail.body().contains("secret transcript"));
        HttpResponse<String> anonymous = request("POST", "/me/lessons/" + LESSON_ID + "/attempts", null, "{}");
        assertEquals(401, anonymous.statusCode());

        HttpResponse<String> started = request("POST", "/me/lessons/" + LESSON_ID + "/attempts", token, "{}");
        assertEquals(201, started.statusCode(), started.body());
        String attemptId = JsonPath.read(started.body(), "$.attempt_id");
        assertFalse(started.body().contains("correct_answer"));
        assertFalse(started.body().contains("secret transcript"));
        HttpResponse<String> resumed = request("POST", "/me/lessons/" + LESSON_ID + "/attempts", token, "{}");
        assertEquals(attemptId, JsonPath.read(resumed.body(), "$.attempt_id"));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM learning_attempt WHERE user_id=? AND content_id=?", Integer.class,
                UUID.fromString(JsonPath.read(request("GET", "/auth/session", token, null).body(), "$.user.user_id")), LESSON_ID));
    }

    @Test void supersededOrHiddenAttemptResumesAndRevocationBlocksFurtherStudy() throws Exception {
        String token = learnerToken();
        String unrelated = learnerToken();
        Files.createDirectories(TEST_MEDIA);
        Files.write(TEST_MEDIA.resolve("snapshot.wav"), new byte[] {1, 2, 3});
        db.update("UPDATE lesson_content SET audio_relative_path='snapshot.wav' WHERE content_id=?", LESSON_ID);
        String route = "/me/lessons/" + LESSON_ID + "/attempts";
        String attemptId = JsonPath.read(request("POST", route, token, "{}").body(), "$.attempt_id");
        String audio = "/lessons/" + LESSON_ID + "/audio-assets/a1?attempt_id=" + attemptId;

        db.update("UPDATE lesson_content SET status='hidden' WHERE content_id=?", LESSON_ID);
        assertEquals(404, request("POST", route, unrelated, "{}").statusCode());
        assertEquals(attemptId, JsonPath.read(request("POST", route, token, "{}").body(), "$.attempt_id"));
        assertEquals(200, request("GET", audio, token, null).statusCode());
        assertEquals(404, request("GET", audio, unrelated, null).statusCode());

        UUID newContent = UUID.randomUUID();
        db.update("UPDATE lesson_content SET status='superseded' WHERE content_id=?", LESSON_ID);
        db.update("""
            INSERT INTO lesson_content(content_id,source_key,lesson_id,version,title,band,band_id,topic,topic_id,
                status,payload,payload_checksum_sha256)
            SELECT ?,source_key || '-updated',lesson_id,2,title,band,band_id,topic,topic_id,
                'published',jsonb_set(payload,'{version}','2'),payload_checksum_sha256
            FROM lesson_content WHERE content_id=?
            """, newContent, LESSON_ID);
        try {
            String newRoute = "/me/lessons/" + newContent + "/attempts";
            var resumed = request("POST", newRoute, token, "{}");
            assertEquals(attemptId, JsonPath.read(resumed.body(), "$.attempt_id"));
            assertEquals(LESSON_ID.toString(), JsonPath.read(resumed.body(), "$.content_id"));
            db.update("UPDATE lesson_content SET status='revoked' WHERE content_id=?", LESSON_ID);
            assertEquals(410, request("GET", audio, token, null).statusCode());
            var blocked = request("PUT", route + "/" + attemptId + "/vocabulary/v1", token, "{\"seen\":true}");
            assertEquals(410, blocked.statusCode(), blocked.body());
            assertEquals("LESSON_VERSION_REVOKED", JsonPath.read(blocked.body(), "$.error.code"));
            assertEquals(200, request("GET", route + "/" + attemptId, token, null).statusCode());
            var fresh = request("POST", newRoute, token, "{}");
            assertEquals(newContent.toString(), JsonPath.read(fresh.body(), "$.content_id"));
        } finally {
            db.update("DELETE FROM learning_attempt WHERE content_id=?", newContent);
            db.update("DELETE FROM lesson_content WHERE content_id=?", newContent);
        }
    }

    @Test void learnerCannotReadDraftOrAnotherLearnersAttempt() throws Exception {
        String tokenA = learnerToken();
        String tokenB = learnerToken();
        String attemptId = JsonPath.read(request("POST", "/me/lessons/" + LESSON_ID + "/attempts", tokenA, "{}").body(), "$.attempt_id");
        HttpResponse<String> forbidden = request("GET", "/me/lessons/" + LESSON_ID + "/attempts/" + attemptId, tokenB, null);
        assertEquals(404, forbidden.statusCode(), forbidden.body());
        db.update("UPDATE lesson_content SET status='draft' WHERE content_id=?", LESSON_ID);
        HttpResponse<String> hidden = request("POST", "/me/lessons/" + LESSON_ID + "/attempts", tokenB, "{}");
        assertEquals(404, hidden.statusCode(), hidden.body());
        assertEquals("LESSON_NOT_FOUND", JsonPath.read(hidden.body(), "$.error.code"));
        HttpResponse<String> hiddenDetail = request("GET", "/lessons/" + LESSON_ID, tokenB, null);
        assertEquals(404, hiddenDetail.statusCode());
    }

    @Test void listeningSubmissionRequiresAllAnswersAndIsIdempotent() throws Exception {
        String token = learnerToken();
        String attemptId = JsonPath.read(request("POST", "/me/lessons/" + LESSON_ID + "/attempts", token, "{}").body(), "$.attempt_id");
        completeVocabulary(token, attemptId);
        HttpResponse<String> savedDraft = request("PUT", "/me/lessons/" + LESSON_ID + "/attempts/" + attemptId + "/listening/drafts/q1", token,
                "{\"answer\":\"yes\"}");
        assertEquals(200, savedDraft.statusCode(), savedDraft.body());
        assertEquals("yes", JsonPath.read(request("GET", "/me/lessons/" + LESSON_ID + "/attempts/" + attemptId, token, null).body(),
                "$.listening_drafts[0].answer.answer"));
        HttpResponse<String> incomplete = request("POST", "/me/lessons/" + LESSON_ID + "/attempts/" + attemptId + "/listening/submissions", token,
                "{\"idempotency_key\":\"" + UUID.randomUUID() + "\",\"answers\":[]}");
        assertEquals(400, incomplete.statusCode(), incomplete.body());
        String key = UUID.randomUUID().toString();
        String body = "{\"idempotency_key\":\"" + key + "\",\"answers\":[{\"question_id\":\"q1\",\"answer\":\"yes\"}]}";
        HttpResponse<String> submitted = request("POST", "/me/lessons/" + LESSON_ID + "/attempts/" + attemptId + "/listening/submissions", token, body);
        assertEquals(200, submitted.statusCode(), submitted.body());
        assertEquals(1, ((Number) JsonPath.read(submitted.body(), "$.correct")).intValue());
        assertTrue(submitted.body().contains("secret transcript"));
        HttpResponse<String> replay = request("POST", "/me/lessons/" + LESSON_ID + "/attempts/" + attemptId + "/listening/submissions", token, body);
        assertEquals(200, replay.statusCode(), replay.body());
        assertEquals((Object) JsonPath.parse(submitted.body()).json(), JsonPath.parse(replay.body()).json());
        HttpResponse<String> keyReuse = request("POST", "/me/lessons/" + LESSON_ID + "/attempts/" + attemptId + "/listening/submissions", token,
                "{\"idempotency_key\":\"" + key + "\",\"answers\":[{\"question_id\":\"q1\",\"answer\":\"no\"}]}");
        assertEquals(409, keyReuse.statusCode());
        assertEquals("IDEMPOTENCY_KEY_REUSED", JsonPath.read(keyReuse.body(), "$.error.code"));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM learning_submission WHERE attempt_id=? AND kind='listening'", Integer.class, UUID.fromString(attemptId)));
    }

    @Test void writingCompletesAttemptOnlyAfterListeningAndHistoryIsUserScoped() throws Exception {
        String token = learnerToken();
        String attemptId = JsonPath.read(request("POST", "/me/lessons/" + LESSON_ID + "/attempts", token, "{}").body(), "$.attempt_id");
        HttpResponse<String> writingTooEarly = request("POST", "/me/lessons/" + LESSON_ID + "/attempts/" + attemptId + "/writing/submissions", token,
                "{\"idempotency_key\":\"" + UUID.randomUUID() + "\",\"answers\":[{\"prompt_id\":\"p1\",\"text\":\"I show empathy today.\"},{\"prompt_id\":\"p2\",\"text\":\"I will support my friend.\"}]}");
        assertEquals(400, writingTooEarly.statusCode());

        completeVocabulary(token, attemptId);
        request("POST", "/me/lessons/" + LESSON_ID + "/attempts/" + attemptId + "/listening/submissions", token,
                "{\"idempotency_key\":\"" + UUID.randomUUID() + "\",\"answers\":[{\"question_id\":\"q1\",\"answer\":\"yes\"}]}");
        HttpResponse<String> savedWritingDraft = request("PUT", "/me/lessons/" + LESSON_ID + "/attempts/" + attemptId + "/writing/drafts/p1", token,
                "{\"text\":\"I show empathy today.\"}");
        assertEquals(200, savedWritingDraft.statusCode(), savedWritingDraft.body());

        HttpResponse<String> invalidSentence = request("POST", "/me/lessons/" + LESSON_ID + "/attempts/" + attemptId + "/writing/submissions", token,
                "{\"idempotency_key\":\"" + UUID.randomUUID() + "\",\"answers\":[{\"prompt_id\":\"p1\",\"text\":\"a\"},{\"prompt_id\":\"p2\",\"text\":\"I will support my friend.\"}]}");
        assertEquals(400, invalidSentence.statusCode());

        String writeKey = UUID.randomUUID().toString();
        String writeBody = "{\"idempotency_key\":\"" + writeKey + "\",\"answers\":[{\"prompt_id\":\"p1\",\"text\":\"I show empathy today.\"},{\"prompt_id\":\"p2\",\"text\":\"I will support my friend.\"}]}";
        HttpResponse<String> written = request("POST", "/me/lessons/" + LESSON_ID + "/attempts/" + attemptId + "/writing/submissions", token, writeBody);
        assertEquals(200, written.statusCode(), written.body());
        assertEquals(Boolean.TRUE, JsonPath.read(written.body(), "$.completed"));
        HttpResponse<String> replay = request("POST", "/me/lessons/" + LESSON_ID + "/attempts/" + attemptId + "/writing/submissions", token, writeBody);
        assertEquals((Object) JsonPath.parse(written.body()).json(), JsonPath.parse(replay.body()).json());
        HttpResponse<String> duplicate = request("POST", "/me/lessons/" + LESSON_ID + "/attempts/" + attemptId + "/writing/submissions", token,
                "{\"idempotency_key\":\"" + UUID.randomUUID() + "\",\"answers\":[{\"prompt_id\":\"p1\",\"text\":\"I show empathy today.\"},{\"prompt_id\":\"p2\",\"text\":\"I will support my friend.\"}]}");
        assertEquals(409, duplicate.statusCode());
        assertEquals("completed", JsonPath.read(request("GET", "/me/lessons/" + LESSON_ID + "/attempts/" + attemptId, token, null).body(), "$.status"));
        assertEquals(1, ((Number) JsonPath.read(request("GET", "/me/learning/history", token, null).body(), "$.total")).intValue());
        String repeatId = JsonPath.read(request("POST", "/me/lessons/" + LESSON_ID + "/attempts",
                token, "{}").body(), "$.attempt_id");
        assertNotEquals(attemptId, repeatId);
        completeVocabulary(token, repeatId);
        String repeatPath = "/me/lessons/" + LESSON_ID + "/attempts/" + repeatId;
        assertEquals(200, request("POST", repeatPath + "/listening/submissions", token,
                """
                {"idempotency_key":"%s","answers":[{"question_id":"q1","answer":"yes"}]}
                """.formatted(UUID.randomUUID())).statusCode());
        var repeat = request("POST", repeatPath + "/writing/submissions", token,
                writeBody.replace(writeKey, UUID.randomUUID().toString()));
        assertEquals(200, repeat.statusCode(), repeat.body());
        assertEquals(0, ((Number) JsonPath.read(repeat.body(), "$.points.awarded_points")).intValue());
        assertEquals(3, db.queryForObject("SELECT count(*) FROM review_milestone WHERE source_attempt_id=?",
                Integer.class, UUID.fromString(attemptId)));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM review_milestone WHERE source_attempt_id=?",
                Integer.class, UUID.fromString(repeatId)));
    }
    @Test void adminCanListRecentAttemptsAndReviewSubmittedAnswers() throws Exception {
        String learner = learnerToken();
        String profile = request("GET", "/me", learner, null).body();
        String username = JsonPath.read(profile, "$.username");
        String userId = JsonPath.read(profile, "$.user_id");
        String attemptId = JsonPath.read(request("POST", "/me/lessons/" + LESSON_ID + "/attempts", learner, "{}").body(), "$.attempt_id");
        String attemptPath = "/me/lessons/" + LESSON_ID + "/attempts/" + attemptId;
        completeVocabulary(learner, attemptId);
        var listening = request("POST", attemptPath + "/listening/submissions", learner,
                "{\"idempotency_key\":\"" + UUID.randomUUID() + "\",\"answers\":[{\"question_id\":\"q1\",\"answer\":\"yes\"}]}");
        assertEquals(200, listening.statusCode(), listening.body());
        var writing = request("POST", attemptPath + "/writing/submissions", learner,
                "{\"idempotency_key\":\"" + UUID.randomUUID() + "\",\"answers\":[{\"prompt_id\":\"p1\",\"text\":\"I show empathy today.\"},{\"prompt_id\":\"p2\",\"text\":\"I will support my friend.\"}]}");
        assertEquals(200, writing.statusCode(), writing.body());

        assertEquals(401, request("GET", "/admin/learning/attempts", null, null).statusCode());
        assertEquals(403, request("GET", "/admin/learning/attempts", learner, null).statusCode());
        String admin = adminToken();
        var list = request("GET", "/admin/learning/attempts?status=completed&page=0&size=20", admin, null);
        assertEquals(200, list.statusCode(), list.body());
        assertEquals(java.util.List.of(attemptId), JsonPath.read(list.body(), "$.items[?(@.attempt_id == '" + attemptId + "')].attempt_id"));
        assertEquals(java.util.List.of(username), JsonPath.read(list.body(), "$.items[?(@.attempt_id == '" + attemptId + "')].username"));
        assertEquals(java.util.List.of(userId), JsonPath.read(list.body(), "$.items[?(@.attempt_id == '" + attemptId + "')].user_id"));

        assertEquals(401, request("GET", "/admin/learning/attempts/" + attemptId, null, null).statusCode());
        assertEquals(403, request("GET", "/admin/learning/attempts/" + attemptId, learner, null).statusCode());
        assertEquals(400, request("GET", "/admin/learning/attempts?status=unknown", admin, null).statusCode());
        assertEquals(404, request("GET", "/admin/learning/attempts/" + UUID.randomUUID(), admin, null).statusCode());
        var detail = request("GET", "/admin/learning/attempts/" + attemptId, admin, null);
        assertEquals(200, detail.statusCode(), detail.body());
        assertEquals(attemptId, JsonPath.read(detail.body(), "$.attempt_id"));
        assertEquals(username, JsonPath.read(detail.body(), "$.username"));
        assertEquals("Learning fixture", JsonPath.read(detail.body(), "$.lesson.title"));
        assertEquals(Boolean.TRUE, JsonPath.read(detail.body(), "$.completion_too_fast"));
        assertTrue(((Number) JsonPath.read(detail.body(), "$.observed_seconds")).intValue()
                < ((Number) JsonPath.read(detail.body(), "$.threshold_seconds")).intValue());
        assertTrue(detail.body().contains("I show empathy today."));
        assertTrue(detail.body().contains("yes"));
        assertEquals(2, ((Number) JsonPath.read(detail.body(), "$.submissions.length()" )).intValue());
    }

}
