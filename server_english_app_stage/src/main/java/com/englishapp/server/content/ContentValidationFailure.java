package com.englishapp.server.content;

import java.util.List;
import java.util.Map;

public class ContentValidationFailure extends RuntimeException {
    private final List<Map<String, String>> fields;
    public ContentValidationFailure(List<Map<String, String>> fields) {
        super("Bài học chưa đủ điều kiện xuất bản.");
        this.fields = List.copyOf(fields);
    }
    public List<Map<String, String>> fields() { return fields; }
}
