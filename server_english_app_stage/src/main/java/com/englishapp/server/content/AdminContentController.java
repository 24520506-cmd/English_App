package com.englishapp.server.content;

import com.englishapp.server.auth.ApiFailure;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/admin")
public class AdminContentController {
    private final ContentAdminService content;

    public AdminContentController(ContentAdminService content) { this.content = content; }

    public record TopicRequest(String id, String label, String description, Boolean active) { }
    public record TopicOrderRequest(List<String> topic_ids) { }
    public record ReasonRequest(String reason) { }
    public record TtsRequest(String text, String voice) { }

    @GetMapping("/topics")
    Map<String, Object> topics(Authentication auth) { adminId(auth); return content.topics(); }

    @PostMapping("/topics")
    Map<String, Object> createTopic(Authentication auth, @RequestBody TopicRequest request) {
        if (request == null) throw validation();
        return content.createTopic(adminId(auth), request.id(), request.label(), request.description());
    }

    @PutMapping("/topics/order")
    Map<String, Object> reorderTopics(Authentication auth, @RequestBody TopicOrderRequest request) {
        if (request == null) throw validation();
        return content.reorderTopics(adminId(auth), request.topic_ids());
    }

    @PutMapping("/topics/{topicId}")
    Map<String, Object> updateTopic(Authentication auth, @PathVariable String topicId, @RequestBody TopicRequest request) {
        if (request == null) throw validation();
        return content.updateTopic(adminId(auth), topicId, request.label(), request.description(), request.active());
    }

    @GetMapping("/topics/{topicId}/events")
    Map<String, Object> topicEvents(Authentication auth, @PathVariable String topicId) {
        adminId(auth); return content.topicEvents(topicId);
    }

    @GetMapping("/lessons")
    Map<String, Object> lessons(Authentication auth, @RequestParam(required = false) String status) {
        adminId(auth); return content.lessons(status);
    }

    @PostMapping("/lessons")
    Map<String, Object> createLesson(Authentication auth, @RequestBody JsonNode lesson) {
        return content.createLesson(adminId(auth), lesson);
    }

    @GetMapping("/lessons/{contentId}")
    Map<String, Object> lesson(Authentication auth, @PathVariable UUID contentId) {
        return content.lesson(adminId(auth), contentId);
    }

    @PutMapping("/lessons/{contentId}")
    Map<String, Object> updateLesson(Authentication auth, @PathVariable UUID contentId, @RequestBody JsonNode lesson) {
        return content.updateLesson(adminId(auth), contentId, lesson);
    }

    @GetMapping("/lessons/{contentId}/validation")
    Map<String, Object> validateLesson(Authentication auth, @PathVariable UUID contentId) {
        return content.validate(adminId(auth), contentId);
    }

    @PostMapping("/lessons/{contentId}/publish")
    Map<String, Object> publish(Authentication auth, @PathVariable UUID contentId) {
        return content.publish(adminId(auth), contentId);
    }

    @PostMapping("/lessons/{contentId}/hide")
    Map<String, Object> hide(Authentication auth, @PathVariable UUID contentId, @RequestBody(required = false) ReasonRequest request) {
        return content.hide(adminId(auth), contentId, request == null ? null : request.reason());
    }

    @PostMapping("/lessons/{contentId}/revoke")
    Map<String, Object> revoke(Authentication auth, @PathVariable UUID contentId, @RequestBody ReasonRequest request) {
        if (request == null) throw validation();
        return content.revoke(adminId(auth), contentId, request.reason());
    }

    @PostMapping(value = "/lessons/{contentId}/audio-assets/{assetId}/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    Map<String, Object> uploadAudio(Authentication auth, @PathVariable UUID contentId, @PathVariable String assetId,
            @RequestParam("file") MultipartFile file) {
        return content.uploadAudio(adminId(auth), contentId, assetId, file);
    }

    @PostMapping("/lessons/{contentId}/audio-assets/{assetId}/tts")
    Map<String, Object> generateTts(Authentication auth, @PathVariable UUID contentId, @PathVariable String assetId,
            @RequestBody TtsRequest request) {
        if (request == null) throw validation();
        return content.generateTts(adminId(auth), contentId, assetId, request.text(), request.voice());
    }

    @PostMapping("/lessons/{contentId}/audio-assets/{assetId}/approve")
    Map<String, Object> approveAudio(Authentication auth, @PathVariable UUID contentId, @PathVariable String assetId) {
        return content.approveAudio(adminId(auth), contentId, assetId);
    }

    @GetMapping("/lessons/{contentId}/audio-assets/{assetId}")
    ResponseEntity<Resource> previewAudio(Authentication auth, @PathVariable UUID contentId, @PathVariable String assetId) {
        Path file = content.previewAudio(adminId(auth), contentId, assetId);
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store")
                .contentType(MediaType.parseMediaType("audio/wav")).body(new FileSystemResource(file));
    }

    @GetMapping("/lessons/{contentId}/events")
    Map<String, Object> events(Authentication auth, @PathVariable UUID contentId) {
        adminId(auth);
        Map<String, Object> lesson = content.lesson(adminId(auth), contentId);
        String entry = String.valueOf(lesson.get("entry_id"));
        try { return content.events(UUID.fromString(entry)); }
        catch (IllegalArgumentException invalid) { throw new ApiFailure("LESSON_NOT_FOUND", HttpStatus.NOT_FOUND, "Không tìm thấy nội dung."); }
    }

    private static UUID adminId(Authentication principal) {
        boolean admin = principal != null && principal.getAuthorities().stream()
                .anyMatch(authority -> "ROLE_ADMIN".equals(authority.getAuthority()));
        if (!admin) throw new ApiFailure("FORBIDDEN", HttpStatus.FORBIDDEN, "Không có quyền thực hiện thao tác này.");
        return UUID.fromString(principal.getName());
    }

    private static ApiFailure validation() {
        return new ApiFailure("VALIDATION_ERROR", HttpStatus.BAD_REQUEST, "Vui lòng kiểm tra thông tin đã nhập.");
    }
}
