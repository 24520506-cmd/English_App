package com.englishapp.server.content;

import com.englishapp.server.auth.ApiFailure;
import io.swagger.v3.oas.annotations.Operation;
import java.net.URI;
import java.util.Map;
import java.util.UUID;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/v1/me")
public class ReviewController {
    private final ReviewService review;
    private final ContentMediaStorage media;
    private final ObjectMapper json;
    public ReviewController(ReviewService review, ObjectMapper json, ContentMediaStorage media) {
        this.review = review; this.json = json; this.media = media;
    }

    public record DraftRequest(JsonNode answer) { }
    public record SubmissionRequest(String idempotency_key, JsonNode vocabulary, JsonNode listening,
            String audio_asset_id, Long played_ms, String writing_text) { }
    public record ReminderPreferenceRequest(Boolean enabled) { }
    public record PushDeviceRequest(String device_key, String push_token) { }

    @GetMapping("/reviews")
    @Operation(summary = "Read the learner's review milestones")
    Map<String, Object> milestones(Authentication principal) { return review.milestones(learnerId(principal)); }

    @PostMapping("/reviews/{sourceAttemptId}")
    @Operation(summary = "Start or resume a review session from a completed lesson snapshot")
    Map<String, Object> start(Authentication principal, @PathVariable UUID sourceAttemptId) {
        return review.start(learnerId(principal), sourceAttemptId);
    }

    @GetMapping("/reviews/attempts/{reviewAttemptId}")
    @Operation(summary = "Read an owned review attempt and saved drafts")
    Map<String, Object> attempt(Authentication principal, @PathVariable UUID reviewAttemptId) {
        return review.attempt(learnerId(principal), reviewAttemptId);
    }

    @GetMapping("/reviews/attempts/{reviewAttemptId}/audio")
    @Operation(summary = "Stream audio for an owned review snapshot, including hidden lessons")
    ResponseEntity<Resource> audio(Authentication principal, @PathVariable UUID reviewAttemptId) {
        String relative = review.audioRelativePath(learnerId(principal), reviewAttemptId);
        String cdn = media.cdnUrl(relative);
        if (cdn != null) return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(cdn)).build();
        Resource resource = media.resource(relative);
        if (resource == null) throw notFound();
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("audio/wav")).body(resource);
    }

    @PutMapping("/reviews/attempts/{reviewAttemptId}/drafts/{kind}/{itemId}")
    @Operation(summary = "Save a review answer draft")
    Map<String, Object> draft(Authentication principal, @PathVariable UUID reviewAttemptId, @PathVariable String kind,
            @PathVariable String itemId, @RequestBody DraftRequest request) {
        if (request == null || request.answer() == null) throw validation();
        return review.saveDraft(learnerId(principal), reviewAttemptId, kind, itemId, request.answer());
    }

    @PostMapping("/reviews/attempts/{reviewAttemptId}/submissions")
    @Operation(summary = "Submit reviewed vocabulary and complete an active milestone")
    JsonNode submit(Authentication principal, @PathVariable UUID reviewAttemptId, @RequestBody SubmissionRequest request) {
        if (request == null || request.idempotency_key() == null || request.vocabulary() == null)
            throw validation();
        UUID key;
        try { key = UUID.fromString(request.idempotency_key()); }
        catch (IllegalArgumentException e) { throw validation(); }
        boolean legacy = request.listening() != null || request.audio_asset_id() != null
                || request.played_ms() != null || request.writing_text() != null;
        if (legacy && (request.listening() == null || request.audio_asset_id() == null
                || request.played_ms() == null || request.writing_text() == null)) throw validation();
        JsonNode body = legacy ? json.valueToTree(Map.of(
                "vocabulary", request.vocabulary(), "listening", request.listening(), "audio_asset_id", request.audio_asset_id(),
                "played_ms", request.played_ms(), "writing_text", request.writing_text()))
                : json.valueToTree(Map.of("vocabulary", request.vocabulary()));
        return review.submit(learnerId(principal), reviewAttemptId, key, body);
    }

    @GetMapping("/review-history")
    @Operation(summary = "Read paged review history")
    Map<String, Object> history(Authentication principal, @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        PageWindow window = PageWindow.of(page, size);
        return review.history(learnerId(principal), window.page(), window.size());
    }

    @GetMapping("/review-reminders")
    Map<String, Object> reminderPreferences(Authentication principal) { return review.preferences(learnerId(principal)); }

    @PutMapping("/review-reminders")
    Map<String, Object> updateReminderPreferences(Authentication principal, @RequestBody ReminderPreferenceRequest request) {
        if (request == null || request.enabled() == null) throw validation();
        return review.updatePreferences(learnerId(principal), request.enabled());
    }

    @PutMapping("/review-reminders/devices")
    Map<String, Object> registerDevice(Authentication principal, @RequestBody PushDeviceRequest request) {
        if (request == null) throw validation();
        return review.upsertDevice(learnerId(principal), request.device_key(), request.push_token());
    }

    @DeleteMapping("/review-reminders/devices/{deviceKey}")
    Map<String, Object> removeDevice(Authentication principal, @PathVariable String deviceKey) {
        return review.removeDevice(learnerId(principal), deviceKey);
    }

    private static UUID learnerId(Authentication principal) {
        boolean learner = principal != null && principal.getAuthorities().stream()
                .anyMatch(authority -> "ROLE_LEARNER".equals(authority.getAuthority()));
        if (!learner) throw new ApiFailure("FORBIDDEN", HttpStatus.FORBIDDEN, "Không có quyền thực hiện thao tác này.");
        return UUID.fromString(principal.getName());
    }
    private static ApiFailure validation() { return new ApiFailure("VALIDATION_ERROR", HttpStatus.BAD_REQUEST, "Vui lòng kiểm tra thông tin đã nhập."); }
    private static ApiFailure notFound() { return new ApiFailure("LESSON_NOT_FOUND", HttpStatus.NOT_FOUND, "Không tìm thấy bài học."); }
}
