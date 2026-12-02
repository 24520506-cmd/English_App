package com.englishapp.server.content;

import com.englishapp.server.auth.ApiFailure;
import io.swagger.v3.oas.annotations.Operation;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/me/learning/attempts/{attemptId}/writing-feedback")
public class WritingFeedbackController {
    private final WritingFeedbackService feedback;
    public WritingFeedbackController(WritingFeedbackService feedback) { this.feedback = feedback; }

    public record CorrectionRequest(String prompt_id, String text) { }

    @GetMapping
    @Operation(summary = "Read AI writing feedback jobs and writing versions")
    Map<String, Object> read(Authentication principal, @PathVariable UUID attemptId) {
        return feedback.getFeedback(learnerId(principal), attemptId);
    }

    @PostMapping("/{jobId}/retry")
    @Operation(summary = "Retry a failed writing feedback job while its call allowance remains")
    Map<String, Object> retry(Authentication principal, @PathVariable UUID attemptId, @PathVariable UUID jobId) {
        return feedback.retry(learnerId(principal), attemptId, jobId);
    }

    @PostMapping("/corrections")
    @Operation(summary = "Submit one corrected writing version for a prompt")
    Map<String, Object> correction(Authentication principal, @PathVariable UUID attemptId,
            @RequestBody CorrectionRequest request) {
        if (request == null || request.prompt_id() == null || request.text() == null)
            throw new ApiFailure("VALIDATION_ERROR", HttpStatus.BAD_REQUEST, "Vui lòng kiểm tra câu sửa.");
        return feedback.correct(learnerId(principal), attemptId, request.prompt_id(), request.text());
    }

    private static UUID learnerId(Authentication principal) {
        boolean learner = principal != null && principal.getAuthorities().stream()
                .anyMatch(authority -> "ROLE_LEARNER".equals(authority.getAuthority()));
        if (!learner) throw new ApiFailure("FORBIDDEN", HttpStatus.FORBIDDEN, "Không có quyền thực hiện thao tác này.");
        return UUID.fromString(principal.getName());
    }
}
