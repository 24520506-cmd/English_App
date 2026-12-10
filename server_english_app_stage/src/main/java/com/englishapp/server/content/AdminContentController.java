package com.englishapp.server.content;

import com.englishapp.server.auth.ApiFailure;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
    private final AudioUploadJobService uploadJobs;

    public AdminContentController(ContentAdminService content, AudioUploadJobService uploadJobs) {
        this.content = content; this.uploadJobs = uploadJobs;
    }

    public record TopicRequest(String id, String label, String description, Boolean active) { }
    public record TopicOrderRequest(List<String> topic_ids) { }
    public record ReasonRequest(String reason) { }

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
    Map<String, Object> topicEvents(Authentication auth, @PathVariable String topicId,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) {
        adminId(auth); return content.topicEvents(topicId, PageWindow.of(page, size));
    }

    @GetMapping("/lessons")
    Map<String, Object> lessons(Authentication auth, @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) {
        adminId(auth); return content.lessons(status, PageWindow.of(page, size));
    }

    @PostMapping("/lessons")
    Map<String, Object> createLesson(Authentication auth, @RequestBody JsonNode lesson) {
        return content.createLesson(adminId(auth), lesson);
    }

    @GetMapping("/lessons/{lessonId}")
    Map<String, Object> lesson(Authentication auth, @PathVariable("lessonId") UUID contentId) {
        return content.lesson(adminId(auth), contentId);
    }

    @PutMapping("/lessons/{lessonId}")
    Map<String, Object> updateLesson(Authentication auth, @PathVariable("lessonId") UUID contentId, @RequestBody JsonNode lesson) {
        return content.updateLesson(adminId(auth), contentId, lesson);
    }

    @GetMapping("/lessons/{lessonId}/validation")
    Map<String, Object> validateLesson(Authentication auth, @PathVariable("lessonId") UUID contentId) {
        return content.validate(adminId(auth), contentId);
    }

    @PostMapping("/lessons/{lessonId}/publish")
    Map<String, Object> publish(Authentication auth, @PathVariable("lessonId") UUID contentId) {
        return content.publish(adminId(auth), contentId);
    }

    @PostMapping("/lessons/{lessonId}/hide")
    Map<String, Object> hide(Authentication auth, @PathVariable("lessonId") UUID contentId, @RequestBody(required = false) ReasonRequest request) {
        return content.hide(adminId(auth), contentId, request == null ? null : request.reason());
    }

    @PostMapping("/lessons/{lessonId}/revoke")
    Map<String, Object> revoke(Authentication auth, @PathVariable("lessonId") UUID contentId, @RequestBody ReasonRequest request) {
        if (request == null) throw validation();
        return content.revoke(adminId(auth), contentId, request.reason());
    }

    @PostMapping(value = "/lessons/{lessonId}/audio-assets/{assetId}/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<Map<String, Object>> uploadAudio(Authentication auth, @PathVariable("lessonId") UUID contentId, @PathVariable String assetId,
            @RequestParam("file") MultipartFile file) {
        return ResponseEntity.accepted().body(uploadJobs.enqueue(adminId(auth), contentId, assetId, file));
    }

    @GetMapping("/audio-upload-jobs/{jobId}")
    Map<String, Object> audioUploadJob(Authentication auth, @PathVariable UUID jobId) {
        adminId(auth); return uploadJobs.get(jobId);
    }

    @PostMapping("/lessons/{lessonId}/audio-assets/{assetId}/approve")
    Map<String, Object> approveAudio(Authentication auth, @PathVariable("lessonId") UUID contentId, @PathVariable String assetId) {
        return content.approveAudio(adminId(auth), contentId, assetId);
    }

    @GetMapping("/lessons/{lessonId}/audio-assets/{assetId}")
    ResponseEntity<Resource> previewAudio(Authentication auth, @PathVariable("lessonId") UUID contentId, @PathVariable String assetId) {
        Resource file = content.previewAudio(adminId(auth), contentId, assetId);
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store")
                .contentType(MediaType.parseMediaType("audio/wav")).body(file);
    }

    @GetMapping("/lessons/{lessonId}/events")
    Map<String, Object> events(Authentication auth, @PathVariable("lessonId") UUID contentId,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) {
        adminId(auth);
        Map<String, Object> lesson = content.lesson(adminId(auth), contentId);
        String entry = String.valueOf(lesson.get("entry_id"));
        try { return content.events(UUID.fromString(entry), PageWindow.of(page, size)); }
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
