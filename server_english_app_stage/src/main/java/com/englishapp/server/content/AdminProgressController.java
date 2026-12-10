package com.englishapp.server.content;

import com.englishapp.server.auth.ApiFailure;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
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

@RestController
@RequestMapping({"/api/v1/admin/progress", "/api/v1/admin/public-names"})
public class AdminProgressController {
    private final AdminProgressService service;
    public AdminProgressController(AdminProgressService service) { this.service = service; }

    public record ResolveReportRequest(String action, String note) { }
    public record VisibilityRequest(Boolean hidden, String reason) { }
    public record BlockedTermRequest(String term) { }

    @GetMapping("/name-reports")
    Map<String, Object> reports(Authentication auth, @RequestParam(defaultValue = "open") String status,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) {
        adminId(auth); PageWindow window = PageWindow.of(page, size);
        return service.reports(status.equals("all") ? null : status, window);
    }

    @PostMapping("/name-reports/{reportId}/resolve")
    Map<String, Object> resolveReport(Authentication auth, @PathVariable UUID reportId, @RequestBody ResolveReportRequest request) {
        if (request == null) throw validation();
        return service.resolveReport(adminId(auth), reportId, request.action(), request.note());
    }

    @PutMapping("/public-names/{profileId}/visibility")
    Map<String, Object> visibility(Authentication auth, @PathVariable UUID profileId, @RequestBody VisibilityRequest request) {
        if (request == null || request.hidden() == null) throw validation();
        return service.visibility(adminId(auth), profileId, request.hidden(), request.reason());
    }

    @GetMapping("/blocked-name-terms")
    Map<String, Object> blockedTerms(Authentication auth) { adminId(auth); return service.blockedTerms(); }

    @PostMapping("/blocked-name-terms")
    Map<String, Object> addBlockedTerm(Authentication auth, @RequestBody BlockedTermRequest request) {
        if (request == null) throw validation();
        return service.addBlockedTerm(adminId(auth), request.term());
    }

    @DeleteMapping("/blocked-name-terms/{termId}")
    Map<String, Object> disableBlockedTerm(Authentication auth, @PathVariable UUID termId) {
        return service.disableBlockedTerm(adminId(auth), termId);
    }

    @GetMapping("/anomalies")
    Map<String, Object> anomalies(Authentication auth, @RequestParam(defaultValue = "all") String type,
            @RequestParam(defaultValue = "100") int limit) {
        adminId(auth); return service.anomalies(type, limit);
    }

    private static UUID adminId(Authentication principal) {
        boolean admin = principal != null && principal.getAuthorities().stream()
                .anyMatch(authority -> "ROLE_ADMIN".equals(authority.getAuthority()));
        if (!admin) throw new ApiFailure("FORBIDDEN", HttpStatus.FORBIDDEN, "Không có quyền thực hiện thao tác này.");
        return UUID.fromString(principal.getName());
    }
    private static ApiFailure validation() { return new ApiFailure("VALIDATION_ERROR", HttpStatus.BAD_REQUEST, "Vui lòng kiểm tra thông tin đã nhập."); }
}
