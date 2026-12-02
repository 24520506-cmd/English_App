package com.englishapp.server.content;

import com.englishapp.server.auth.ApiFailure;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
public class WritingFeedbackWorker {
    private final WritingFeedbackService feedback;
    private final AiFeedbackProvider provider;
    private final ObjectMapper json;

    public WritingFeedbackWorker(WritingFeedbackService feedback, AiFeedbackProvider provider, ObjectMapper json) {
        this.feedback = feedback; this.provider = provider; this.json = json;
    }

    @Scheduled(fixedDelayString = "${app.feedback.poll-ms:5000}")
    public void processOne() {
        if (!provider.isConfigured()) return;
        WritingFeedbackService.JobClaim job = feedback.claimNext();
        if (job == null || !feedback.beginProviderCall(job)) return;
        try {
            JsonNode masked = feedback.maskForProvider(json.readTree(job.requestBody()));
            JsonNode result = provider.review(masked);
            feedback.saveSuccess(job, result);
        } catch (Exception failure) {
            String code = failure instanceof ApiFailure apiFailure && "AI_SCHEMA_INVALID".equals(apiFailure.code())
                    || "AI_SCHEMA_INVALID".equals(failure.getMessage())
                    ? "invalid_schema" : "provider_error";
            feedback.saveFailure(job, code);
        }
    }
}
