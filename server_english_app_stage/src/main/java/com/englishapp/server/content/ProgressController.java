package com.englishapp.server.content;

import com.englishapp.server.auth.ApiFailure;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/me")
public class ProgressController {
    private final ProgressService progress;
    private final PublicNameService names;
    public ProgressController(ProgressService progress, PublicNameService names) { this.progress = progress; this.names = names; }

    public record PublicNameRequest(String display_name) { }
    public record ReportRequest(String public_profile_id, String reason, String details) { }

    @GetMapping("/progress")
    Map<String, Object> summary(Authentication auth) { return progress.summary(learnerId(auth)); }

    @GetMapping("/ranking")
    Map<String, Object> ranking(Authentication auth, @RequestParam(defaultValue = "week") String period,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) {
        return progress.ranking(learnerId(auth), period, page, size);
    }

    @GetMapping("/public-name")
    Map<String, Object> publicName(Authentication auth) { return names.profile(learnerId(auth)); }

    @PutMapping("/public-name")
    Map<String, Object> updatePublicName(Authentication auth, @RequestBody PublicNameRequest request) {
        if (request == null) throw validation();
        return names.update(learnerId(auth), request.display_name());
    }

    @PostMapping("/public-name/reports")
    Map<String, Object> reportPublicName(Authentication auth, @RequestBody ReportRequest request) {
        if (request == null) throw validation();
        return names.report(learnerId(auth), request.public_profile_id(), request.reason(), request.details());
    }

    private static UUID learnerId(Authentication principal) {
        boolean learner = principal != null && principal.getAuthorities().stream()
                .anyMatch(authority -> "ROLE_LEARNER".equals(authority.getAuthority()));
        if (!learner) throw new ApiFailure("FORBIDDEN", HttpStatus.FORBIDDEN, "Không có quyền thực hiện thao tác này.");
        return UUID.fromString(principal.getName());
    }
    private static ApiFailure validation() { return new ApiFailure("VALIDATION_ERROR", HttpStatus.BAD_REQUEST, "Vui lòng kiểm tra thông tin đã nhập."); }
}
