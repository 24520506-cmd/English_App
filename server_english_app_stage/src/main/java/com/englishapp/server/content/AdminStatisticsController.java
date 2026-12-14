package com.englishapp.server.content;

import com.englishapp.server.auth.ApiFailure;
import java.time.LocalDate;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/statistics")
public class AdminStatisticsController {
    private final AdminStatisticsService service;

    public AdminStatisticsController(AdminStatisticsService service) {
        this.service = service;
    }

    @GetMapping("/overview")
    Map<String, Object> overview(Authentication auth,
            @RequestParam(required = false) LocalDate from,
            @RequestParam(required = false) LocalDate to) {
        boolean admin = auth != null && auth.getAuthorities().stream()
                .anyMatch(authority -> "ROLE_ADMIN".equals(authority.getAuthority()));
        if (!admin) throw new ApiFailure("FORBIDDEN", HttpStatus.FORBIDDEN,
                "Không có quyền thực hiện thao tác này.");
        LocalDate end = to == null ? LocalDate.now() : to;
        LocalDate start = from == null ? end.minusDays(29) : from;
        if (start.isAfter(end) || start.isBefore(end.minusDays(89))) {
            throw new ApiFailure("VALIDATION_ERROR", HttpStatus.BAD_REQUEST,
                    "Khoảng thời gian phải hợp lệ và không dài quá 90 ngày.");
        }
        return service.overview(start, end);
    }
}
