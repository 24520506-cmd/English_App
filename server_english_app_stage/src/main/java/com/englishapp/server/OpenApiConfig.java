package com.englishapp.server;

import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import io.swagger.v3.oas.models.parameters.Parameter;
import java.math.BigDecimal;
import java.util.List;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@OpenAPIDefinition(
        info = @Info(title = "English App API", version = "v1"),
        security = @SecurityRequirement(name = "bearerAuth"))
@SecurityScheme(name = "bearerAuth", type = SecuritySchemeType.HTTP, scheme = "bearer",
        bearerFormat = "Access token")
public class OpenApiConfig {
    @Bean
    OpenApiCustomizer apiContractCustomizer() {
        return openApi -> {
            if (openApi.getPaths() == null) return;
            openApi.getPaths().forEach((path, pathItem) -> pathItem.readOperationsMap().forEach((method, operation) -> {
                boolean publicOperation = isPublic(path, method.name());
                String replacement = replacementPath(path, method.name());
                operation.setSecurity(publicOperation ? List.of() :
                        List.of(new io.swagger.v3.oas.models.security.SecurityRequirement().addList("bearerAuth")));
                operation.setTags(List.of(tag(path)));
                if (operation.getSummary() == null || operation.getSummary().isBlank())
                    operation.setSummary(summary(method.name(), path, operation.getOperationId()));
                if (operation.getDescription() == null || operation.getDescription().isBlank())
                    operation.setDescription(publicOperation ? "Public endpoint; bearer authentication is not required."
                            : path.startsWith("/api/v1/admin/")
                            ? "Requires a valid bearer token and the admin role."
                            : path.startsWith("/api/v1/lessons")
                            ? "Requires a valid bearer token and the learner role."
                            : "Requires a valid bearer token. User-specific data is scoped to the authenticated account.");
                if (replacement != null) {
                    operation.setDeprecated(true);
                    if (operation.getOperationId() != null && !operation.getOperationId().endsWith("Legacy"))
                        operation.setOperationId(operation.getOperationId() + "Legacy");
                    operation.setDescription("Deprecated compatibility route. Use `" + replacement + "` instead. "
                            + operation.getDescription());
                }
                if (isPaginated(path)) {
                    String pagination = "Uses zero-based page (default 0) and size (default 50, maximum 100); "
                            + "the response retains its collection field and adds pagination metadata.";
                    operation.setDescription(operation.getDescription() + " " + pagination);
                    documentPaginationParameters(operation);
                }
                setSuccessResponse(operation, path, method.name());
                addResponse(operation, "400", "Invalid request parameters or body. Error responses use the shared error envelope.");
                if (path.contains("{"))
                    addResponse(operation, "404", "The requested resource was not found or is not visible to this account.");
                if (!publicOperation) {
                    addResponse(operation, "401", "Missing, expired, revoked, or invalid bearer authentication.");
                    addResponse(operation, "403", "The authenticated account does not have the required role.");
                }
                if (path.contains("/password-reset/") || path.contains("/contact-changes")
                        || path.contains("/email-verifications") || path.contains("/public-name"))
                    addResponse(operation, "429", "The operation is temporarily rate limited or under a cooldown.");
                if (path.contains("/attempts") || path.contains("/publish") || path.contains("/revoke")
                        || path.contains("/contact-changes")
                        || (!method.name().equals("GET") && path.contains("/topics")))
                    addResponse(operation, "409", "The requested transition conflicts with the current resource state.");
            }));
        };
    }

    private static boolean isPublic(String path, String method) {
        if (path.equals("/api/v1/users") || path.equals("/api/v1/auth/login") || path.equals("/api/v1/auth/refresh"))
            return method.equals("POST");
        if (path.startsWith("/api/v1/auth/password-reset/")) return method.equals("POST");
        if (path.equals("/api/v1/topics") || path.equals("/api/v1/bands")) return method.equals("GET");
        return false;
    }

    private static String tag(String path) {
        if (path.startsWith("/api/v1/admin/progress/") || path.startsWith("/api/v1/admin/public-names/"))
            return "Admin · Public name moderation";
        if (path.startsWith("/api/v1/admin/")) return "Admin · Content";
        if (path.startsWith("/api/v1/auth/") || path.equals("/api/v1/users") || path.startsWith("/api/v1/me/sessions")
                || path.contains("/contacts/") || path.contains("/security/"))
            return "Account and authentication";
        if (path.contains("/reviews") || path.contains("/review-")) return "Review";
        if (path.contains("/progress") || path.contains("/ranking") || path.contains("/public-name")) return "Progress and ranking";
        if (path.contains("/attempts") || path.contains("/learning/")) return "Learning";
        if (path.contains("/catalog") || path.startsWith("/api/v1/lessons") || path.contains("/topics") || path.contains("/bands"))
            return "Lesson catalog";
        return "Account and preferences";
    }

    private static String summary(String method, String path, String operationId) {
        if (operationId != null && !operationId.isBlank()) {
            String words = operationId.replaceAll("([a-z0-9])([A-Z])", "$1 $2").replace('_', ' ');
            return words.substring(0, 1).toUpperCase() + words.substring(1);
        }
        String resource = path.substring(path.lastIndexOf('/') + 1);
        if (resource.startsWith("{") && path.lastIndexOf('/') > 0)
            resource = path.substring(path.lastIndexOf('/', path.lastIndexOf('/') - 1) + 1, path.lastIndexOf('/'));
        resource = resource.replaceAll("[{}]", "").replace('-', ' ');
        String verb = switch (method) {
            case "GET" -> "Get";
            case "POST" -> "Create or submit";
            case "PUT", "PATCH" -> "Update";
            case "DELETE" -> "Delete";
            default -> method;
        };
        return verb + " " + resource;
    }

    private static boolean isPaginated(String path) {
        return path.equals("/api/v1/lessons") || path.equals("/api/v1/me/catalog")
                || path.equals("/api/v1/me/learning/history") || path.equals("/api/v1/me/ranking")
                || path.equals("/api/v1/me/review-history") || path.equals("/api/v1/admin/lessons")
                || path.equals("/api/v1/admin/progress/name-reports")
                || path.equals("/api/v1/admin/topics/{topicId}/events")
                || path.equals("/api/v1/admin/lessons/{lessonId}/events");
    }

    private static String replacementPath(String path, String method) {
        if (path.equals("/api/v1/me") && (method.equals("GET") || method.equals("PATCH")))
            return "/api/v1/me/profile";
        if (path.startsWith("/api/v1/me/contact-changes"))
            return path.replace("/api/v1/me/contact-changes", "/api/v1/me/contacts/changes");
        if (path.startsWith("/api/v1/me/password-change"))
            return path.replace("/api/v1/me/password-change", "/api/v1/me/security/password-change");
        if (path.startsWith("/api/v1/me/email-verifications"))
            return path.replace("/api/v1/me/email-verifications", "/api/v1/me/contacts/email-verifications");
        if (path.equals("/api/v1/auth/activity")) return "/api/v1/me/activity";
        if (path.startsWith("/api/v1/admin/progress/"))
            return path.replace("/api/v1/admin/progress/", "/api/v1/admin/public-names/");
        return null;
    }

    private static void documentPaginationParameters(io.swagger.v3.oas.models.Operation operation) {
        if (operation.getParameters() == null) return;
        for (Parameter parameter : operation.getParameters()) {
            if (!"page".equals(parameter.getName()) && !"size".equals(parameter.getName())) continue;
            boolean page = "page".equals(parameter.getName());
            parameter.setDescription(page ? "Zero-based page index (default 0)." : "Page length (default 50; 1 to 100)." );
            if (parameter.getSchema() == null) continue;
            parameter.getSchema().setDefault(page ? 0 : 50);
            parameter.getSchema().setMinimum(page ? BigDecimal.ZERO : BigDecimal.ONE);
            parameter.getSchema().setMaximum(page ? null : BigDecimal.valueOf(100));
        }
    }

    private static void setSuccessResponse(io.swagger.v3.oas.models.Operation operation, String path, String method) {
        String status = "200";
        if (method.equals("POST") && (path.equals("/api/v1/users")
                || path.equals("/api/v1/me/lessons/{lessonId}/attempts"))) status = "201";
        else if (method.equals("POST") && (path.equals("/api/v1/auth/password-reset/challenges")
                || path.equals("/api/v1/auth/password-reset/challenges/{challengeId}/resend")
                || path.equals("/api/v1/me/contact-changes")
                || path.equals("/api/v1/me/contact-changes/{changeId}/resend")
                || path.equals("/api/v1/me/contacts/changes")
                || path.equals("/api/v1/me/contacts/changes/{changeId}/resend")
                || path.equals("/api/v1/me/email-verifications")
                || path.equals("/api/v1/me/email-verifications/{challengeId}/resend")
                || path.equals("/api/v1/me/contacts/email-verifications")
                || path.equals("/api/v1/me/contacts/email-verifications/{challengeId}/resend")
                || path.startsWith("/api/v1/admin/lessons/") && path.endsWith("/upload"))) status = "202";
        else if (method.equals("GET") && path.startsWith("/api/v1/lessons/")
                && (path.endsWith("/audio") || path.contains("/audio-assets/"))) status = "302";
        else if ((method.equals("POST") && (path.equals("/api/v1/auth/logout")
                    || path.equals("/api/v1/auth/activity") || path.equals("/api/v1/auth/password-reset/complete")
                    || path.equals("/api/v1/me/password-change") || path.equals("/api/v1/me/security/password-change")
                    || path.equals("/api/v1/me/activity") || path.equals("/api/v1/me/sessions/revoke-all")))
                || (method.equals("DELETE") && (path.equals("/api/v1/me")
                    || path.equals("/api/v1/me/sessions/{sessionId}")))) status = "204";
        if ("200".equals(status)) return;
        if (operation.getResponses() == null) operation.setResponses(new io.swagger.v3.oas.models.responses.ApiResponses());
        io.swagger.v3.oas.models.responses.ApiResponse defaultSuccess = operation.getResponses().remove("200");
        operation.getResponses().put(status, defaultSuccess == null
                ? new io.swagger.v3.oas.models.responses.ApiResponse().description("Successful response.")
                : defaultSuccess);
        if ("302".equals(status)) operation.getResponses().get(status)
                .description("Redirects to the configured CDN URL when media CDN delivery is enabled.");
    }

    private static void addResponse(io.swagger.v3.oas.models.Operation operation, String code, String description) {
        if (operation.getResponses() == null) operation.setResponses(new io.swagger.v3.oas.models.responses.ApiResponses());
        if (!operation.getResponses().containsKey(code))
            operation.getResponses().addApiResponse(code, new io.swagger.v3.oas.models.responses.ApiResponse().description(description));
    }
}
