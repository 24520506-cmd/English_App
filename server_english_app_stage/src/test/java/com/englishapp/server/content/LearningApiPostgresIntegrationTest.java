package com.englishapp.server.content;

import com.jayway.jsonpath.JsonPath;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "TEST_DATABASE_URL", matches = ".+")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class LearningApiPostgresIntegrationTest {
    private static final UUID LESSON_ID = UUID.fromString("77777777-7777-4777-8777-777777777777");
    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getenv("TEST_DATABASE_URL"));
        registry.add("spring.datasource.username", () -> System.getenv().getOrDefault("TEST_DATABASE_USER", "english_app"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("TEST_DATABASE_PASSWORD", ""));
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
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

    private void completeVocabulary(String token, String attemptId) throws Exception {
        for (String item : new String[] {"v1", "v2", "v3", "v4", "v5"}) {
            HttpResponse<String> response = request("PUT", "/me/lessons/" + LESSON_ID + "/attempts/" + attemptId + "/vocabulary/" + item,
                    token, "{\"seen\":true}");
            assertEquals(200, response.statusCode(), response.body());
        }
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
        request("POST", "/me/lessons/" + LESSON_ID + "/attempts/" + attemptId + "/listening/audio-completions", token,
                "{\"audio_asset_id\":\"a1\",\"played_ms\":10000}");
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
        assertEquals(submitted.body(), replay.body());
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
        request("POST", "/me/lessons/" + LESSON_ID + "/attempts/" + attemptId + "/listening/audio-completions", token,
                "{\"audio_asset_id\":\"a1\",\"played_ms\":10000}");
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
        assertTrue(JsonPath.read(written.body(), "$.completed"));
        HttpResponse<String> replay = request("POST", "/me/lessons/" + LESSON_ID + "/attempts/" + attemptId + "/writing/submissions", token, writeBody);
        assertEquals(written.body(), replay.body());
        HttpResponse<String> duplicate = request("POST", "/me/lessons/" + LESSON_ID + "/attempts/" + attemptId + "/writing/submissions", token,
                "{\"idempotency_key\":\"" + UUID.randomUUID() + "\",\"answers\":[{\"prompt_id\":\"p1\",\"text\":\"I show empathy today.\"},{\"prompt_id\":\"p2\",\"text\":\"I will support my friend.\"}]}");
        assertEquals(409, duplicate.statusCode());
        assertEquals("completed", JsonPath.read(request("GET", "/me/lessons/" + LESSON_ID + "/attempts/" + attemptId, token, null).body(), "$.status"));
        assertEquals(1, ((Number) JsonPath.read(request("GET", "/me/learning/history", token, null).body(), "$.total")).intValue());
    }
}
