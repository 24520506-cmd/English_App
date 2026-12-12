package com.englishapp.server.content;

import com.englishapp.server.auth.ApiFailure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/lessons")
public class LessonContentController {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final ContentMediaStorage media;

    public LessonContentController(JdbcTemplate db, ObjectMapper json, ContentMediaStorage media) {
        this.db = db;
        this.json = json;
        this.media = media;
    }

    @GetMapping
    Map<String, Object> list(Authentication principal, @RequestParam(required = false) String band,
            @RequestParam(required = false) String topic, @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        learnerId(principal);
        PageWindow window = PageWindow.of(page, size);
        List<Map<String, Object>> lessons = db.query("SELECT lc.content_id,lc.lesson_id,lc.version,lc.title,b.label AS band,"
                        + "lc.band_id,t.label AS topic,lc.topic_id,lc.status,lc.audio_relative_path IS NOT NULL AS has_audio FROM lesson_content lc "
                        + "JOIN onboarding_topic t ON t.topic_id=lc.topic_id AND t.active=true "
                        + "JOIN onboarding_band b ON b.band_id=lc.band_id AND b.active=true "
                        + "WHERE lc.status='published' AND (?::varchar IS NULL OR lc.band_id=?::varchar OR lower(b.label)=lower(?::varchar)) "
                        + "AND (?::varchar IS NULL OR lc.topic_id=?::varchar OR lower(t.label)=lower(?::varchar)) "
                        + "ORDER BY lc.band,lc.title,lc.content_id LIMIT ? OFFSET ?",
                (rs, ignored) -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("content_id", rs.getObject("content_id").toString());
                    item.put("lesson_id", rs.getString("lesson_id"));
                    item.put("version", rs.getInt("version"));
                    item.put("title", rs.getString("title"));
                    item.put("band", rs.getString("band"));
                    item.put("band_id", rs.getString("band_id"));
                    item.put("topic", rs.getString("topic"));
                    item.put("topic_id", rs.getString("topic_id"));
                    item.put("status", rs.getString("status"));
                    item.put("has_audio", rs.getBoolean("has_audio"));
                    return item;
                }, band, band, band, topic, topic, topic, window.size(), window.offset());
        Long total = db.queryForObject("SELECT count(*) FROM lesson_content lc "
                        + "JOIN onboarding_topic t ON t.topic_id=lc.topic_id AND t.active=true "
                        + "JOIN onboarding_band b ON b.band_id=lc.band_id AND b.active=true "
                        + "WHERE lc.status='published' AND (?::varchar IS NULL OR lc.band_id=?::varchar OR lower(b.label)=lower(?::varchar)) "
                        + "AND (?::varchar IS NULL OR lc.topic_id=?::varchar OR lower(t.label)=lower(?::varchar))",
                Long.class, band, band, band, topic, topic, topic);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("lessons", lessons);
        response.put("pagination", window.metadata(total == null ? 0 : total));
        return response;
    }

    @GetMapping("/{lessonId}")
    JsonNode detail(Authentication principal, @PathVariable("lessonId") UUID contentId) {
        UUID userId = learnerId(principal);
        JsonNode payload = db.query("SELECT payload::text FROM lesson_content WHERE content_id=? AND status='published'",
                (rs, ignored) -> parse(rs.getString(1)), contentId).stream().findFirst()
                .orElseGet(() -> db.query("SELECT a.lesson_snapshot::text FROM learning_attempt a "
                                + "JOIN lesson_content lc ON lc.content_id=a.content_id WHERE a.user_id=? "
                                + "AND a.content_id=? AND a.status='in_progress' AND lc.status IN ('hidden','superseded')",
                        (rs, ignored) -> parse(rs.getString(1)), userId, contentId)
                        .stream().findFirst().orElseThrow(this::notFound));
        return LearningService.learnerLesson(payload);
    }

    @GetMapping("/{lessonId}/audio")
    ResponseEntity<Resource> audio(Authentication principal, @PathVariable("lessonId") UUID contentId) {
        learnerId(principal);
        String relative = db.query("SELECT audio_relative_path FROM lesson_content WHERE content_id=? AND status='published'",
                (rs, ignored) -> rs.getString(1), contentId).stream().findFirst().orElseThrow(this::notFound);
        return audioResponse(relative);
    }

    @GetMapping("/{lessonId}/audio-assets/{assetId}")
    ResponseEntity<Resource> audioAsset(Authentication principal, @PathVariable("lessonId") UUID contentId,
            @PathVariable String assetId, @RequestParam(name = "attempt_id", required = false) UUID attemptId) {
        UUID userId = learnerId(principal);
        List<Map<String, Object>> rows;
        if (attemptId == null) {
            rows = db.query("SELECT payload::text,audio_relative_path FROM lesson_content "
                            + "WHERE content_id=? AND status='published'", (rs, row) -> audioSource(rs.getString(1), rs.getString(2)),
                    contentId);
        } else {
            rows = db.query("SELECT a.lesson_snapshot::text,a.audio_relative_path_snapshot,lc.status "
                            + "FROM learning_attempt a JOIN lesson_content lc ON lc.content_id=a.content_id "
                            + "WHERE a.user_id=? AND a.content_id=? AND a.attempt_id=?", (rs, row) -> {
                        if ("revoked".equals(rs.getString(3))) throw new ApiFailure(
                                "LESSON_VERSION_REVOKED", HttpStatus.GONE, "Phiên bản bài học này đã bị thu hồi.");
                        return audioSource(rs.getString(1), rs.getString(2));
                    }, userId, contentId, attemptId);
        }
        if (rows.isEmpty()) throw notFound();
        JsonNode lesson = parse((String) rows.getFirst().get("payload"));
        String relative = null;
        if (lesson.path("audio_assets").isArray()) for (JsonNode asset : lesson.path("audio_assets")) {
            if (!asset.path("asset_id").asString("").equals(assetId)) continue;
            if (lesson.path("listening").path("audio_asset_id").asString("").equals(assetId))
                relative = (String) rows.getFirst().get("audio");
            if (relative == null || relative.isBlank()) {
                relative = asset.path("file_name").asString("");
                if (relative.isBlank()) relative = asset.path("file_url").asString("");
            }
            break;
        }
        return audioResponse(relative);
    }

    private static Map<String, Object> audioSource(String payload, String path) {
        return Map.of("payload", payload, "audio", path == null ? "" : path);
    }

    private ResponseEntity<Resource> audioResponse(String relative) {
        String cdn = media.cdnUrl(relative);
        if (cdn != null) return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(cdn)).build();
        Resource resource = media.resource(relative);
        if (resource == null) throw notFound();
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("audio/wav")).body(resource);
    }

    private JsonNode parse(String value) {
        try { return json.readTree(value); }
        catch (Exception error) { throw new IllegalStateException("Invalid lesson JSON in database", error); }
    }

    private ApiFailure notFound() {
        return new ApiFailure("LESSON_NOT_FOUND", HttpStatus.NOT_FOUND, "Không tìm thấy bài học.");
    }

    private static UUID learnerId(Authentication principal) {
        boolean learner = principal != null && principal.getAuthorities().stream()
                .anyMatch(authority -> "ROLE_LEARNER".equals(authority.getAuthority()));
        if (!learner) throw new ApiFailure("FORBIDDEN", HttpStatus.FORBIDDEN,
                "Không có quyền thực hiện thao tác này.");
        return UUID.fromString(principal.getName());
    }
}
