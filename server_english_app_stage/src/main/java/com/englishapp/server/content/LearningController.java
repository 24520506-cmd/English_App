package com.englishapp.server.content;

import com.englishapp.server.auth.ApiFailure;
import java.util.Map;
import java.util.UUID;
import io.swagger.v3.oas.annotations.Operation;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/me")
public class LearningController {
    private final LearningService learning;
    public LearningController(LearningService learning) { this.learning = learning; }

    public record VocabularyProgressRequest(Boolean seen) { }
    public record ListeningDraftRequest(String answer) { }
    public record WritingDraftRequest(String text) { }
    public record AudioCompletionRequest(String audio_asset_id, Long played_ms) { }
    public record ListeningSubmissionRequest(String idempotency_key, JsonNode answers) { }
    public record WritingSubmissionRequest(String idempotency_key, JsonNode answers,
            String timezone_id, Long utc_offset_seconds) { }

    @PostMapping("/lessons/{lessonId}/attempts")
    @Operation(summary = "Start or resume a lesson attempt", description = "Requires learner bearer auth. Resumes the learner's open attempt or creates an immutable published lesson snapshot.")
    ResponseEntity<Map<String, Object>> start(Authentication principal, @PathVariable("lessonId") UUID contentId) {
        return ResponseEntity.status(HttpStatus.CREATED).body(learning.start(learnerId(principal), contentId));
    }

    @GetMapping("/lessons/{lessonId}/attempts/{attemptId}")
    @Operation(summary = "Read own lesson attempt", description = "Returns saved progress and the attempt snapshot; another learner's attempt is hidden as not found.")
    Map<String, Object> attempt(Authentication principal, @PathVariable("lessonId") UUID contentId, @PathVariable UUID attemptId) {
        return learning.attempt(learnerId(principal), contentId, attemptId);
    }

    @PutMapping("/lessons/{lessonId}/attempts/{attemptId}/vocabulary/{itemId}")
    @Operation(summary = "Save vocabulary item progress", description = "Marks an item seen/unseen in the current learner's attempt.")
    Map<String, Object> vocabulary(Authentication principal, @PathVariable("lessonId") UUID contentId, @PathVariable UUID attemptId,
            @PathVariable String itemId, @RequestBody VocabularyProgressRequest request) {
        if (request == null || request.seen() == null) throw validation();
        return learning.markVocabulary(learnerId(principal), contentId, attemptId, itemId, request.seen());
    }

    @PutMapping("/lessons/{lessonId}/attempts/{attemptId}/listening/drafts/{questionId}")
    @Operation(summary = "Save a listening answer draft", description = "Saves the learner's answer for resuming later; does not submit or grade it.")
    Map<String, Object> listeningDraft(Authentication principal, @PathVariable("lessonId") UUID contentId, @PathVariable UUID attemptId,
            @PathVariable String questionId, @RequestBody ListeningDraftRequest request) {
        if (request == null || request.answer() == null) throw validation();
        return learning.saveListeningDraft(learnerId(principal), contentId, attemptId, questionId, request.answer());
    }

    @PutMapping("/lessons/{lessonId}/attempts/{attemptId}/writing/drafts/{promptId}")
    @Operation(summary = "Save a writing answer draft", description = "Saves the learner's sentence for resuming later; does not submit or complete the lesson.")
    Map<String, Object> writingDraft(Authentication principal, @PathVariable("lessonId") UUID contentId, @PathVariable UUID attemptId,
            @PathVariable String promptId, @RequestBody WritingDraftRequest request) {
        if (request == null || request.text() == null) throw validation();
        return learning.saveWritingDraft(learnerId(principal), contentId, attemptId, promptId, request.text());
    }

    @PostMapping("/lessons/{lessonId}/attempts/{attemptId}/listening/audio-completions")
    @Operation(summary = "Acknowledge completed listening audio", description = "Requires an approved duration and reported playback at least as long as the asset.")
    Map<String, Object> audioCompletion(Authentication principal, @PathVariable("lessonId") UUID contentId, @PathVariable UUID attemptId,
            @RequestBody AudioCompletionRequest request) {
        if (request == null || request.audio_asset_id() == null || request.played_ms() == null || request.played_ms() < 0)
            throw validation();
        return learning.completeAudio(learnerId(principal), contentId, attemptId, request.audio_asset_id(), request.played_ms());
    }

    @PostMapping("/lessons/{lessonId}/attempts/{attemptId}/listening/submissions")
    @Operation(summary = "Submit and grade listening answers", description = "Requires complete vocabulary and a nonblank answer for every question. Audio playback completion is tracked separately and is not required to submit. Transcript and answer explanations are returned only after submission.")
    Object listening(Authentication principal, @PathVariable("lessonId") UUID contentId, @PathVariable UUID attemptId,
            @RequestBody ListeningSubmissionRequest request) {
        if (request == null || request.answers() == null) throw validation();
        return learning.submitListening(learnerId(principal), contentId, attemptId, key(request.idempotency_key()), request.answers());
    }

    @PostMapping("/lessons/{lessonId}/attempts/{attemptId}/writing/submissions")
    @Operation(summary = "Submit writing answers and complete lesson", description = "Requires an accepted listening submission and validates each prompt before completing the attempt.")
    Object writing(Authentication principal, @PathVariable("lessonId") UUID contentId, @PathVariable UUID attemptId,
            @RequestBody WritingSubmissionRequest request) {
        if (request == null || request.answers() == null) throw validation();
        return learning.submitWriting(learnerId(principal), contentId, attemptId, key(request.idempotency_key()),
                request.answers(), request.timezone_id(), request.utc_offset_seconds());
    }

    @GetMapping("/learning/history")
    @Operation(summary = "Read own learning history", description = "Returns paged attempts for the bearer-authenticated learner.")
    Map<String, Object> history(Authentication principal, @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        PageWindow window = PageWindow.of(page, size);
        UUID userId = learnerId(principal);
        long total = learning.historyCount(userId);
        return Map.of("items", learning.history(userId, window.page(), window.size()), "page", page, "size", size,
                "total", total, "pagination", window.metadata(total));
    }

    private static UUID key(String value) {
        try { return UUID.fromString(value); }
        catch (RuntimeException invalid) { throw validation(); }
    }

    private static UUID learnerId(Authentication principal) {
        boolean learner = principal != null && principal.getAuthorities().stream()
                .anyMatch(authority -> "ROLE_LEARNER".equals(authority.getAuthority()));
        if (!learner) throw new ApiFailure("FORBIDDEN", HttpStatus.FORBIDDEN, "Không có quyền thực hiện thao tác này.");
        return UUID.fromString(principal.getName());
    }

    private static ApiFailure validation() {
        return new ApiFailure("VALIDATION_ERROR", HttpStatus.BAD_REQUEST, "Vui lòng kiểm tra thông tin đã nhập.");
    }
}
