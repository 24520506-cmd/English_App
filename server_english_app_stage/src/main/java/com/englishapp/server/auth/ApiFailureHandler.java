package com.englishapp.server.auth;

import java.util.Map;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import com.englishapp.server.content.ContentValidationFailure;
import com.englishapp.server.content.PublicNameCooldownFailure;

@RestControllerAdvice
public class ApiFailureHandler {
    @ExceptionHandler(ApiFailure.class)
    ResponseEntity<Map<String, Object>> handle(ApiFailure failure, HttpServletRequest request) {
        String requestId = ApiRequestLoggingFilter.requestId(request);
        request.setAttribute(ApiRequestLoggingFilter.ERROR_CODE_ATTRIBUTE, failure.code());
        return ResponseEntity.status(failure.status())
                .header(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS, "X-Request-Id")
                .header("X-Request-Id", requestId)
                .body(Map.of("error", Map.of("code", failure.code(), "message", failure.getMessage(),
                        "request_id", requestId)));
    }

    @ExceptionHandler(ContentValidationFailure.class)
    ResponseEntity<Map<String, Object>> contentValidation(ContentValidationFailure failure, HttpServletRequest request) {
        String requestId = ApiRequestLoggingFilter.requestId(request);
        request.setAttribute(ApiRequestLoggingFilter.ERROR_CODE_ATTRIBUTE, "CONTENT_VALIDATION_FAILED");
        return ResponseEntity.badRequest().header(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS, "X-Request-Id")
                .header("X-Request-Id", requestId)
                .body(Map.of("error", Map.of("code", "CONTENT_VALIDATION_FAILED", "message", failure.getMessage(),
                        "request_id", requestId, "fields", failure.fields())));
    }

    @ExceptionHandler(PublicNameCooldownFailure.class)
    ResponseEntity<Map<String, Object>> publicNameCooldown(PublicNameCooldownFailure failure, HttpServletRequest request) {
        String requestId = ApiRequestLoggingFilter.requestId(request);
        request.setAttribute(ApiRequestLoggingFilter.ERROR_CODE_ATTRIBUTE, "PUBLIC_NAME_CHANGE_COOLDOWN");
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).header(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS, "X-Request-Id")
                .header("X-Request-Id", requestId)
                .body(Map.of("error", Map.of("code", "PUBLIC_NAME_CHANGE_COOLDOWN", "message", failure.getMessage(),
                        "request_id", requestId, "next_change_at", failure.nextChangeAt().toString())));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Map<String, Object>> malformedJson(HttpMessageNotReadableException ignored,
            HttpServletRequest request) {
        return handle(new ApiFailure("VALIDATION_ERROR", HttpStatus.BAD_REQUEST,
                "Vui lòng kiểm tra định dạng dữ liệu đã gửi."), request);
    }
}
