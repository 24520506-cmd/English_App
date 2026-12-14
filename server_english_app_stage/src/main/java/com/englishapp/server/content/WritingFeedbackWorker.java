package com.englishapp.server.content;

import com.englishapp.server.auth.ApiFailure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
public class WritingFeedbackWorker {
    private static final Logger log = LoggerFactory.getLogger(WritingFeedbackWorker.class);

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
            if (failure instanceof HttpAiFeedbackProvider.ProviderHttpException providerFailure) {
                String code = providerFailure.errorCode();
                log.warn("Writing feedback AI provider HTTP error: job_id={} code={} message={}",
                        job.jobId(), code, providerFailure.providerMessage());
                feedback.saveFailure(job, code);
            } else if (failure instanceof HttpAiFeedbackProvider.InvalidResponseException invalidResponse) {
                log.warn("Writing feedback AI response rejected: job_id={} code=invalid_schema reason={} finish_reason={}",
                        job.jobId(), invalidResponse.reason(), invalidResponse.finishReason());
                feedback.saveFailure(job, "invalid_schema");
            } else if (failure instanceof WritingFeedbackService.AiResponseValidationFailure validationFailure) {
                log.warn("Writing feedback AI result rejected: job_id={} code=invalid_schema reason={}",
                        job.jobId(), validationFailure.reason());
                feedback.saveFailure(job, "invalid_schema");
            } else {
                String code = failure instanceof ApiFailure apiFailure && "AI_SCHEMA_INVALID".equals(apiFailure.code())
                        ? "invalid_schema" : "provider_error";
                log.warn("Writing feedback provider error: job_id={} code={} exception={}",
                        job.jobId(), code, failure.getClass().getSimpleName());
                feedback.saveFailure(job, code);
            }
        }
    }
}
