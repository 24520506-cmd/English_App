package com.englishapp.server.content;

import com.englishapp.server.auth.ApiFailure;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/learning/attempts")
public class AdminLearningController {
    private final AdminLearningService service;
    public AdminLearningController(AdminLearningService service) { this.service = service; }

    @GetMapping
    Map<String, Object> recent(Authentication auth, @RequestParam(defaultValue = "all") String status,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        adminId(auth);
        return service.recent(status, PageWindow.of(page, size));
    }

    @GetMapping("/{attemptId}")
    Map<String, Object> detail(Authentication auth, @PathVariable UUID attemptId) {
        adminId(auth);
        return service.detail(attemptId);
    }

    private static void adminId(Authentication principal) {
        boolean admin = principal != null && principal.getAuthorities().stream()
                .anyMatch(authority -> "ROLE_ADMIN".equals(authority.getAuthority()));
        if (!admin) throw new ApiFailure("FORBIDDEN", HttpStatus.FORBIDDEN, "Không có quyền thực hiện thao tác này.");
    }
}
