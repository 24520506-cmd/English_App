package com.englishapp.server.content;

import com.englishapp.server.auth.ApiFailure;
import java.util.Map;
import org.springframework.http.HttpStatus;

record PageWindow(int page, int size, long offset) {
    static PageWindow of(int page, int size) {
        if (page < 0 || size < 1 || size > 100)
            throw new ApiFailure("VALIDATION_ERROR", HttpStatus.BAD_REQUEST,
                    "page phải từ 0 trở lên và size phải từ 1 đến 100.");
        return new PageWindow(page, size, (long) page * size);
    }

    Map<String, Object> metadata(long totalElements) {
        return Map.of("page", page, "size", size, "total_elements", totalElements,
                "total_pages", (totalElements + size - 1) / size);
    }
}
