package com.englishapp.server.content;

import com.englishapp.server.auth.ApiFailure;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.core.io.Resource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@Service
public class ContentAdminService {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final ContentMediaStorage media;
    private final TransactionTemplate transactions;

    public ContentAdminService(JdbcTemplate db, ObjectMapper json, ContentMediaStorage media,
            TransactionTemplate transactions) {
        this.db = db; this.json = json; this.media = media; this.transactions = transactions;
    }

    public Map<String, Object> topics() {
        List<Map<String, Object>> items = db.query("SELECT topic_id,label,description,sort_order,active,admin_managed,updated_at "
                        + "FROM onboarding_topic ORDER BY sort_order,topic_id", (rs, row) -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", rs.getString(1)); item.put("label", rs.getString(2)); item.put("description", rs.getString(3));
                    item.put("sort_order", rs.getInt(4)); item.put("active", rs.getBoolean(5));
                    item.put("admin_managed", rs.getBoolean(6)); item.put("updated_at", rs.getTimestamp(7).toInstant().toString());
                    return item;
                });
        return Map.of("topics", items);
    }

    @Transactional
    public Map<String, Object> createTopic(UUID actor, String id, String label, String description) {
        String topicId = topicId(id);
        String normalizedLabel = required(label, 80, "label");
        if (description != null && description.length() > 1000) throw validation("Mô tả chủ đề tối đa 1000 ký tự.");
        Boolean exists = db.queryForObject("SELECT EXISTS(SELECT 1 FROM onboarding_topic WHERE topic_id=? OR lower(label)=lower(?))",
                Boolean.class, topicId, normalizedLabel);
        if (Boolean.TRUE.equals(exists)) throw conflict("TOPIC_ALREADY_EXISTS", "Mã hoặc tên chủ đề đã tồn tại.");
        Integer nextOrder = db.queryForObject("SELECT COALESCE(MAX(sort_order),0)+1 FROM onboarding_topic", Integer.class);
        if (nextOrder == null || nextOrder > Short.MAX_VALUE) throw conflict("TOPIC_ORDER_FULL", "Không còn vị trí sắp xếp chủ đề.");
        db.update("INSERT INTO onboarding_topic(topic_id,label,sort_order,active,description,admin_managed,created_by,updated_by) "
                        + "VALUES (?,?,?,true,?,true,?,?)", topicId, normalizedLabel, nextOrder, description, actor, actor);
        event("topic", topicId, null, null, "created", actor, null, Map.of("label", normalizedLabel));
        return topic(actor, topicId);
    }

    @Transactional
    public Map<String, Object> updateTopic(UUID actor, String id, String label, String description, Boolean active) {
        String topicId = topicId(id);
        Map<String, Object> old = topic(actor, topicId);
        String nextLabel = label == null ? (String) old.get("label") : required(label, 80, "label");
        String nextDescription = description == null ? (String) old.get("description") : description;
        boolean nextActive = active == null ? Boolean.TRUE.equals(old.get("active")) : active;
        if (nextDescription != null && nextDescription.length() > 1000) throw validation("Mô tả chủ đề tối đa 1000 ký tự.");
        Boolean duplicate = db.queryForObject("SELECT EXISTS(SELECT 1 FROM onboarding_topic WHERE lower(label)=lower(?) AND topic_id<>?)",
                Boolean.class, nextLabel, topicId);
        if (Boolean.TRUE.equals(duplicate)) throw conflict("TOPIC_ALREADY_EXISTS", "Tên chủ đề đã tồn tại.");
        db.update("UPDATE onboarding_topic SET label=?,description=?,active=?,admin_managed=true,updated_by=?,updated_at=now() WHERE topic_id=?",
                nextLabel, nextDescription, nextActive, actor, topicId);
        event("topic", topicId, null, null, nextActive ? "updated" : "hidden", actor, null,
                Map.of("active", nextActive, "label", nextLabel));
        return topic(actor, topicId);
    }

    @Transactional
    public Map<String, Object> reorderTopics(UUID actor, List<String> requestedIds) {
        if (requestedIds == null || requestedIds.isEmpty() || requestedIds.stream().anyMatch(v -> v == null || v.isBlank())
                || requestedIds.stream().distinct().count() != requestedIds.size())
            throw validation("Danh sách mã chủ đề không hợp lệ.");
        Integer count = db.queryForObject("SELECT count(*) FROM onboarding_topic", Integer.class);
        if (count == null || count != requestedIds.size()) throw validation("Danh sách phải chứa đúng mọi chủ đề đang quản lý.");
        long max = db.queryForObject("SELECT COALESCE(MAX(sort_order),0) FROM onboarding_topic", Long.class);
        long offset = max + requestedIds.size() + 1;
        if (max + offset > Short.MAX_VALUE) throw conflict("TOPIC_ORDER_FULL", "Không còn vị trí tạm để sắp xếp chủ đề.");
        db.update("UPDATE onboarding_topic SET sort_order=sort_order+?", offset);
        for (int i = 0; i < requestedIds.size(); i++) {
            String topicId = topicId(requestedIds.get(i));
            int changed = db.update("UPDATE onboarding_topic SET sort_order=?,admin_managed=true,updated_by=?,updated_at=now() WHERE topic_id=?",
                    i + 1, actor, topicId);
            if (changed == 0) throw validation("Danh sách chứa mã chủ đề không tồn tại.");
            event("topic", topicId, null, null, "updated", actor, null, Map.of("sort_order", i + 1));
        }
        return topics();
    }

    public Map<String, Object> lessons(String status, PageWindow window) {
        List<Map<String, Object>> items = db.query("SELECT content_id,admin_entry_id,lesson_id,version,title,band_id,topic_id,status,updated_at "
                        + "FROM lesson_content WHERE (?::varchar IS NULL OR status=?::varchar) ORDER BY updated_at DESC,title,content_id LIMIT ? OFFSET ?",
                (rs, row) -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("content_id", rs.getObject(1).toString());
                    item.put("entry_id", rs.getObject(2) == null ? null : rs.getObject(2).toString());
                    item.put("lesson_id", rs.getString(3)); item.put("version", rs.getInt(4)); item.put("title", rs.getString(5));
                    item.put("band_id", rs.getString(6)); item.put("topic_id", rs.getString(7)); item.put("status", rs.getString(8));
                    item.put("updated_at", rs.getTimestamp(9).toInstant().toString()); return item;
                }, status, status, window.size(), window.offset());
        Long total = db.queryForObject("SELECT count(*) FROM lesson_content WHERE (?::varchar IS NULL OR status=?::varchar)",
                Long.class, status, status);
        Map<String, Object> response = new LinkedHashMap<>(); response.put("lessons", items);
        response.put("pagination", window.metadata(total == null ? 0 : total)); return response;
    }

    @Transactional
    public Map<String, Object> createLesson(UUID actor, JsonNode submitted) {
        ObjectNode lesson = normalizeAdminLesson(submitted, null);
        Metadata metadata = metadata(lesson);
        UUID entryId = UUID.randomUUID();
        UUID contentId = UUID.randomUUID();
        lesson.put("version", 1); lesson.put("status", "draft");
        lesson.put("topic", metadata.topicLabel()); lesson.put("topic_id", metadata.topicId());
        lesson.put("band", metadata.bandLabel()); lesson.put("band_id", metadata.bandId());
        db.update("INSERT INTO admin_lesson_entry(entry_id,created_by) VALUES (?,?)", entryId, actor);
        insertLesson(contentId, entryId, lesson, metadata, 1, "draft", "admin:" + entryId + ":1", null);
        event("lesson", null, entryId, contentId, "created", actor, null, Map.of("version", 1));
        return lesson(actor, contentId);
    }

    @Transactional
    public Map<String, Object> updateLesson(UUID actor, UUID contentId, JsonNode submitted) {
        LessonRow current = row(contentId);
        ObjectNode lesson = normalizeAdminLesson(submitted, current.lessonId());
        Metadata metadata = metadata(lesson);
        UUID entryId = current.entryId();
        if (entryId == null) {
            entryId = UUID.randomUUID();
            db.update("INSERT INTO admin_lesson_entry(entry_id,created_by) VALUES (?,?)", entryId, actor);
            db.update("UPDATE lesson_content SET admin_entry_id=? WHERE content_id=?", entryId, contentId);
        }
        String lessonId = lesson.path("lesson_id").asString("");
        if (!current.lessonId().equals(lessonId)) throw validation("lesson_id không thể thay đổi giữa các phiên bản.");
        if ("draft".equals(current.status())) {
            int version = current.version();
            lesson.put("version", version); lesson.put("status", "draft");
            lesson.put("topic", metadata.topicLabel()); lesson.put("topic_id", metadata.topicId());
            lesson.put("band", metadata.bandLabel()); lesson.put("band_id", metadata.bandId());
            updateLessonRow(current.contentId(), lesson, metadata, "draft", current.audioPath());
            db.update("UPDATE admin_lesson_entry SET updated_at=now() WHERE entry_id=?", entryId);
            event("lesson", null, entryId, contentId, "updated", actor, null, Map.of("version", version));
            return lesson(actor, contentId);
        }
        int version = maxVersion(entryId) + 1;
        lesson.put("version", version); lesson.put("status", "draft");
        lesson.put("topic", metadata.topicLabel()); lesson.put("topic_id", metadata.topicId());
        lesson.put("band", metadata.bandLabel()); lesson.put("band_id", metadata.bandId());
        UUID draftId = UUID.randomUUID();
        String sourceKey = "admin:" + entryId + ":" + version;
        insertLesson(draftId, entryId, lesson, metadata, version, "draft", sourceKey, current.audioPath());
        db.update("UPDATE admin_lesson_entry SET updated_at=now() WHERE entry_id=?", entryId);
        event("lesson", null, entryId, draftId, "created", actor, null,
                Map.of("version", version, "copied_from_content_id", contentId.toString()));
        return lesson(actor, draftId);
    }

    public Map<String, Object> lesson(UUID actor, UUID contentId) {
        LessonRow row = row(contentId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content_id", row.contentId().toString()); result.put("entry_id", row.entryId() == null ? "" : row.entryId().toString());
        result.put("lesson_id", row.lessonId()); result.put("version", row.version()); result.put("status", row.status());
        result.put("audio_relative_path", row.audioPath() == null ? "" : row.audioPath()); result.put("lesson", read(row.payload()));
        result.put("validation", validateLesson(read(row.payload()), row.audioPath()));
        return result;
    }

    public Map<String, Object> validate(UUID actor, UUID contentId) {
        LessonRow row = row(contentId);
        return validateLesson(read(row.payload()), row.audioPath());
    }

    @Transactional
    public Map<String, Object> publish(UUID actor, UUID contentId) {
        LessonRow row = row(contentId);
        if (row.entryId() == null) throw conflict("LESSON_NOT_ADMIN_MANAGED", "Tạo bản nháp quản trị trước khi xuất bản.");
        if (!"draft".equals(row.status())) throw conflict("LESSON_DRAFT_REQUIRED", "Chỉ có thể xuất bản bản nháp.");
        JsonNode payload = read(row.payload());
        Map<String, Object> validation = validateLesson(payload, row.audioPath());
        List<Map<String, String>> errors = castErrors(validation.get("errors"));
        if (!errors.isEmpty()) throw new ContentValidationFailure(errors);
        db.update("UPDATE lesson_content SET status='superseded',updated_at=now() WHERE admin_entry_id=? "
                        + "AND status='published' AND content_id<>?", row.entryId(), contentId);
        db.update("UPDATE lesson_content SET status='published',payload=jsonb_set(payload,'{status}','\"published\"'::jsonb),updated_at=now() "
                        + "WHERE content_id=?", contentId);
        db.update("UPDATE admin_lesson_entry SET updated_at=now() WHERE entry_id=?", row.entryId());
        event("lesson", null, row.entryId(), contentId, "published", actor, null, Map.of("version", row.version()));
        Map<String, Object> result = new LinkedHashMap<>(lesson(actor, contentId));
        result.put("published", true); result.put("warnings", validation.get("warnings")); return result;
    }

    @Transactional
    public Map<String, Object> hide(UUID actor, UUID contentId, String reason) {
        LessonRow row = row(contentId);
        if (!"published".equals(row.status())) throw conflict("LESSON_NOT_PUBLISHED", "Chỉ ẩn được phiên bản đang xuất bản.");
        int affected = affectedLearners(contentId);
        db.update("UPDATE lesson_content SET status='hidden',updated_at=now() WHERE content_id=?", contentId);
        event("lesson", null, row.entryId(), contentId, "hidden", actor, reason, Map.of("affected_learners", affected));
        return Map.of("content_id", contentId.toString(), "status", "hidden", "affected_learners", affected);
    }

    @Transactional
    public Map<String, Object> revoke(UUID actor, UUID contentId, String reason) {
        LessonRow row = row(contentId);
        String cleanReason = required(reason, 1000, "reason");
        if ("revoked".equals(row.status())) throw conflict("LESSON_VERSION_ALREADY_REVOKED", "Phiên bản này đã bị thu hồi.");
        int affected = affectedLearners(contentId);
        db.update("UPDATE lesson_content SET status='revoked',updated_at=now() WHERE content_id=?", contentId);
        db.update("INSERT INTO lesson_version_revocation(content_id,reason,revoked_by) VALUES (?,?,?) "
                        + "ON CONFLICT(content_id) DO UPDATE SET reason=EXCLUDED.reason,revoked_by=EXCLUDED.revoked_by,revoked_at=now()",
                contentId, cleanReason, actor);
        event("lesson", null, row.entryId(), contentId, "revoked", actor, cleanReason, Map.of("affected_learners", affected));
        return Map.of("content_id", contentId.toString(), "status", "revoked", "reason", cleanReason, "affected_learners", affected);
    }

    public Map<String, Object> events(UUID entryId, PageWindow window) {
        List<Map<String, Object>> items = db.query("SELECT content_id,action,actor_id,reason,details::text,created_at "
                        + "FROM content_admin_event WHERE entry_id=? ORDER BY created_at DESC,event_id DESC LIMIT ? OFFSET ?", (rs, row) -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("content_id", rs.getObject(1) == null ? "" : rs.getObject(1).toString());
                    item.put("action", rs.getString(2)); item.put("actor_id", rs.getObject(3).toString());
                    item.put("reason", rs.getString(4)); item.put("details", read(rs.getString(5)));
                    item.put("created_at", rs.getTimestamp(6).toInstant().toString()); return item;
                }, entryId, window.size(), window.offset());
        Long total = db.queryForObject("SELECT count(*) FROM content_admin_event WHERE entry_id=?", Long.class, entryId);
        Map<String, Object> response = new LinkedHashMap<>(); response.put("events", items);
        response.put("pagination", window.metadata(total == null ? 0 : total)); return response;
    }

    public Map<String, Object> topicEvents(String topicId, PageWindow window) {
        String id = topicId(topicId);
        List<Map<String, Object>> items = db.query("SELECT action,actor_id,reason,details::text,created_at "
                        + "FROM content_admin_event WHERE topic_id=? ORDER BY created_at DESC,event_id DESC LIMIT ? OFFSET ?", (rs, row) -> {
                    Map<String, Object> item = new LinkedHashMap<>(); item.put("action", rs.getString(1));
                    item.put("actor_id", rs.getObject(2).toString()); item.put("reason", rs.getString(3));
                    item.put("details", read(rs.getString(4))); item.put("created_at", rs.getTimestamp(5).toInstant().toString());
                    return item;
                }, id, window.size(), window.offset());
        Long total = db.queryForObject("SELECT count(*) FROM content_admin_event WHERE topic_id=?", Long.class, id);
        Map<String, Object> response = new LinkedHashMap<>(); response.put("events", items);
        response.put("pagination", window.metadata(total == null ? 0 : total)); return response;
    }

    public Map<String, Object> processAudioUpload(UUID actor, UUID contentId, String assetId, Path stagedFile) {
        LessonRow row = draft(contentId);
        ObjectNode lesson = object(read(row.payload()));
        referencedAsset(lesson, assetId);
        ContentMediaStorage.StoredMedia stored = media.save(row.entryId(), row.version(), stagedFile);
        try {
            return transactions.execute(status -> {
                LessonRow current = draft(contentId);
                if (!row.entryId().equals(current.entryId()) || row.version() != current.version())
                    throw conflict("AUDIO_UPLOAD_STALE", "Bản nháp đã thay đổi trong khi xử lý audio.");
                ObjectNode currentLesson = object(read(current.payload()));
                ObjectNode asset = referencedAsset(currentLesson, assetId);
                updateAsset(asset, stored, "upload", null, null, actor);
                String listeningPath = currentLesson.path("listening").path("audio_asset_id").asString("").equals(assetId)
                        ? stored.relativePath() : current.audioPath();
                db.update("UPDATE lesson_content SET payload=?::jsonb,audio_relative_path=?,updated_at=now() WHERE content_id=?",
                        currentLesson.toString(), listeningPath, contentId);
                event("lesson", null, current.entryId(), contentId, "media_uploaded", actor, null,
                        Map.of("asset_id", assetId, "sha256", stored.sha256(), "duration_seconds", stored.durationSeconds()));
                return Map.of("content_id", contentId.toString(), "asset_id", assetId, "file_name", stored.relativePath(),
                        "duration_seconds", stored.durationSeconds(), "sample_rate_hz", stored.sampleRateHz(),
                        "sha256", stored.sha256(), "approval_status", "pending");
            });
        } catch (RuntimeException failure) {
            media.delete(stored.relativePath());
            throw failure;
        }
    }

    public void ensureAudioUploadTarget(UUID contentId, String assetId) {
        LessonRow row = draft(contentId);
        referencedAsset(object(read(row.payload())), assetId);
    }

    @Transactional
    public Map<String, Object> approveAudio(UUID actor, UUID contentId, String assetId) {
        LessonRow row = draft(contentId);
        ObjectNode lesson = object(read(row.payload()));
        ObjectNode asset = referencedAsset(lesson, assetId);
        String relative = asset.path("file_name").asString("");
        if (lesson.path("listening").path("audio_asset_id").asString("").equals(assetId) && row.audioPath() != null)
            relative = row.audioPath();
        if (!media.exists(relative)) throw conflict("AUDIO_NOT_AVAILABLE", "Tệp audio chưa tải lên hoặc không phát được.");
        ContentMediaStorage.WavInfo info = media.inspect(relative);
        asset.put("duration_seconds", info.durationSeconds()); asset.put("sample_rate_hz", info.sampleRateHz());
        asset.put("approval_status", "approved"); asset.put("status", "approved");
        asset.put("reviewed_by", actor.toString()); asset.put("reviewed_at", java.time.Instant.now().toString());
        db.update("UPDATE lesson_content SET payload=?::jsonb,updated_at=now() WHERE content_id=?", lesson.toString(), contentId);
        event("lesson", null, row.entryId(), contentId, "media_approved", actor, null,
                Map.of("asset_id", assetId, "duration_seconds", info.durationSeconds()));
        return Map.of("content_id", contentId.toString(), "asset_id", assetId, "approval_status", "approved",
                "duration_seconds", info.durationSeconds(), "sample_rate_hz", info.sampleRateHz());
    }

    public Resource previewAudio(UUID actor, UUID contentId, String assetId) {
        LessonRow row = row(contentId);
        ObjectNode lesson = object(read(row.payload()));
        ObjectNode asset = referencedAsset(lesson, assetId);
        String relative = asset.path("file_name").asString("");
        if (lesson.path("listening").path("audio_asset_id").asString("").equals(assetId) && row.audioPath() != null)
            relative = row.audioPath();
        Resource resource = media.resource(relative);
        if (resource == null) throw notFound();
        return resource;
    }

    private Map<String, Object> validateLesson(JsonNode lesson, String listeningPath) {
        List<Map<String, String>> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        requireField(errors, "lesson_id", lesson.path("lesson_id").asString(""), 100);
        requireField(errors, "title", lesson.path("title").asString(""), 300);
        requireField(errors, "objective", lesson.path("objective").asString(""), 2000);
        JsonNode vocabulary = lesson.path("vocabulary");
        if (!vocabulary.isArray() || vocabulary.isEmpty() || vocabulary.size() > 8)
            add(errors, "vocabulary", "Bài học cần ít nhất 1 từ vựng và tối đa 8 từ.");
        Set<String> itemIds = new HashSet<>(); Set<String> headwords = new HashSet<>();
        if (vocabulary.isArray()) for (int i = 0; i < vocabulary.size(); i++) {
            JsonNode item = vocabulary.get(i); String field = "vocabulary[" + i + "]";
            String id = item.path("item_id").asString(""); String headword = item.path("headword").asString("").trim();
            if (id.isBlank() || !itemIds.add(id)) add(errors, field + ".item_id", "Mã từ vựng bắt buộc và không được trùng.");
            if (headword.isBlank() || !headwords.add(normalize(headword))) add(errors, field + ".headword", "Từ chính bắt buộc và không được trùng.");
            requireField(errors, field + ".description_vi", item.path("description_vi").asString(""), 1000);
            requireField(errors, field + ".ipa", item.path("ipa").asString(""), 120);
            requireField(errors, field + ".example", item.path("example").asString(""), 1000);
            requireField(errors, field + ".usage_situation", item.path("usage_situation").asString(""), 1000);
            JsonNode forms = item.path("accepted_forms");
            if (!forms.isArray() || forms.isEmpty() || !containsText(forms, headword)) add(errors, field + ".accepted_forms", "Các dạng chấp nhận phải có từ chính.");
            JsonNode dialogue = item.path("dialogue");
            if (!dialogue.isArray() || dialogue.isEmpty()) add(errors, field + ".dialogue", "Cần ít nhất một lượt hội thoại.");
            else for (int j = 0; j < dialogue.size(); j++) {
                if (dialogue.get(j).path("speaker").asString("").isBlank() || dialogue.get(j).path("text").asString("").isBlank())
                    add(errors, field + ".dialogue[" + j + "]", "Mỗi lượt hội thoại cần người nói và nội dung.");
            }
            String assetId = item.path("audio_asset_id").asString("");
            if (!assetId.isBlank()) validateApprovedAsset(errors, lesson, assetId, null, field + ".audio_asset_id");
        }
        JsonNode listening = lesson.path("listening");
        String listeningAssetId = listening.path("audio_asset_id").asString("");
        if (listeningAssetId.isBlank()) add(errors, "listening.audio_asset_id", "Cần audio bài nghe đã được duyệt.");
        else validateApprovedAsset(errors, lesson, listeningAssetId, listeningPath, "listening.audio_asset_id");
        requireField(errors, "listening.transcript", listening.path("transcript").asString(""), 50000);
        JsonNode questions = listening.path("questions"); int comprehension = 0; int blanks = 0;
        if (!questions.isArray() || questions.isEmpty()) add(errors, "listening.questions", "Cần câu hỏi nghe.");
        else for (int i = 0; i < questions.size(); i++) {
            JsonNode q = questions.get(i); String path = "listening.questions[" + i + "]";
            requireField(errors, path + ".question_id", q.path("question_id").asString(""), 120);
            String type = q.path("type").asString("").toLowerCase(Locale.ROOT);
            if (type.equals("multiple_choice") || type.equals("comprehension")) comprehension++;
            if (type.equals("fill_blank")) blanks++;
            requireField(errors, path + ".question", q.path("question").asString(""), 2000);
            requireField(errors, path + ".correct_answer", q.path("correct_answer").asString(""), 1000);
            requireField(errors, path + ".explanation", q.path("explanation").asString(""), 2000);
            JsonNode accepted = q.path("accepted_answers");
            if (accepted.isArray()) for (int k = 0; k < accepted.size(); k++)
                requireField(errors, path + ".accepted_answers[" + k + "]", accepted.get(k).asString(""), 1000);
            if (type.equals("multiple_choice")) {
                JsonNode options = q.path("options");
                if (!options.isArray() || options.size() < 2) add(errors, path + ".options", "Câu trắc nghiệm cần ít nhất hai lựa chọn.");
                else if (!containsText(options, q.path("correct_answer").asString(""))) add(errors, path + ".correct_answer", "Đáp án đúng phải có trong các lựa chọn.");
            }
        }
        if (comprehension == 0) add(errors, "listening.questions", "Cần ít nhất một câu hỏi hiểu nội dung.");
        if (blanks == 0) add(errors, "listening.questions", "Cần ít nhất một câu điền khuyết.");
        JsonNode writing = lesson.path("writing");
        if (!writing.isArray() || writing.isEmpty() || writing.size() > 3) add(errors, "writing", "Bài học cần ít nhất 1 đề viết và tối đa 3 đề.");
        Set<String> writingTargets = new HashSet<>();
        if (writing.isArray()) for (int i = 0; i < writing.size(); i++) {
            JsonNode prompt = writing.get(i); String field = "writing[" + i + "]";
            String id = prompt.path("prompt_id").asString(""); String target = prompt.path("target_item_id").asString("");
            requireField(errors, field + ".prompt_id", id, 120);
            if (target.isBlank() || !itemIds.contains(target)) add(errors, field + ".target_item_id", "Chọn một từ thuộc bài học.");
            if (!target.isBlank() && !writingTargets.add(target)) add(errors, field + ".target_item_id", "Mỗi tình huống phải dùng một từ mục tiêu khác nhau.");
            requireField(errors, field + ".context", prompt.path("context").asString(""), 1000);
            requireField(errors, field + ".role", prompt.path("role").asString(""), 300);
            requireField(errors, field + ".communicative_goal", prompt.path("communicative_goal").asString(""), 1000);
            requireField(errors, field + ".instruction", prompt.path("instruction").asString(""), 1000);
            JsonNode promptForms = prompt.path("accepted_forms");
            if (!promptForms.isArray() || promptForms.isEmpty()) add(errors, field + ".accepted_forms", "Cần dạng từ được chấp nhận.");
            if (!target.isBlank() && vocabulary.isArray()) for (JsonNode item : vocabulary) if (item.path("item_id").asString("").equals(target)) {
                for (JsonNode form : promptForms) if (!containsText(item.path("accepted_forms"), form.asString("")))
                    add(errors, field + ".accepted_forms", "Các dạng của tình huống phải thuộc từ mục tiêu.");
            }
        }
        if (!listeningPathAvailable(listeningPath, listeningAssetId, lesson)) add(errors, "listening.audio_asset_id", "Tệp audio bài nghe chưa khả dụng.");
        warnMissingTranscriptTargets(warnings, lesson);
        Map<String, Object> result = new LinkedHashMap<>(); result.put("valid", errors.isEmpty());
        result.put("errors", errors); result.put("warnings", warnings); return result;
    }

    private void validateApprovedAsset(List<Map<String, String>> errors, JsonNode lesson, String assetId,
            String listeningPath, String field) {
        JsonNode asset = findAsset(lesson, assetId);
        if (asset == null) { add(errors, field, "Không tìm thấy audio asset trong bài học."); return; }
        String status = asset.path("approval_status").asString(asset.path("status").asString(""));
        if (!"approved".equalsIgnoreCase(status)) add(errors, field, "Admin phải nghe và duyệt audio trước khi xuất bản.");
        String path = listeningPath != null && assetId.equals(lesson.path("listening").path("audio_asset_id").asString(""))
                ? listeningPath : asset.path("file_name").asString("");
        if (!media.exists(path)) { add(errors, field, "Tệp audio không tồn tại hoặc không truy cập được."); return; }
        try { if (media.inspect(path).durationSeconds() <= 0) add(errors, field, "Audio phải có thời lượng lớn hơn 0."); }
        catch (RuntimeException invalid) { add(errors, field, "Audio WAV không giải mã được."); }
    }

    private boolean listeningPathAvailable(String path, String assetId, JsonNode lesson) {
        if (assetId.isBlank()) return false;
        JsonNode asset = findAsset(lesson, assetId);
        String relative = path == null ? "" : path;
        if ((relative.isBlank()) && asset != null) relative = asset.path("file_name").asString("");
        return media.exists(relative);
    }

    private static void warnMissingTranscriptTargets(List<String> warnings, JsonNode lesson) {
        String transcript = normalize(lesson.path("listening").path("transcript").asString(""));
        JsonNode vocabulary = lesson.path("vocabulary");
        if (vocabulary.isArray()) for (JsonNode item : vocabulary) {
            List<String> forms = textValues(item.path("accepted_forms"));
            boolean found = forms.stream().anyMatch(form -> containsPhrase(transcript, normalize(form)));
            if (!found && !item.path("headword").asString("").isBlank())
                warnings.add("listening.transcript: chưa thấy từ mục tiêu '" + item.path("headword").asString() + "' rõ ràng; admin cần nghe xác nhận.");
        }
    }

    private record Metadata(String lessonId, String title, String topicId, String topicLabel,
            String bandId, String bandLabel, String objective) { }
    private record LessonRow(UUID contentId, UUID entryId, String lessonId, int version, String title, String bandId,
            String topicId, String status, String payload, String audioPath, String sourceKey) { }

    private Metadata metadata(JsonNode lesson) {
        String lessonId = required(lesson.path("lesson_id").asString(""), 100, "lesson_id");
        String title = required(lesson.path("title").asString(""), 300, "title");
        String objective = required(lesson.path("objective").asString(""), 2000, "objective");
        String topicId = topicId(lesson.path("topic_id").asString(""));
        String bandId = required(lesson.path("band_id").asString(""), 80, "band_id");
        String topicLabel = db.query("SELECT label FROM onboarding_topic WHERE topic_id=? AND active=true",
                (rs, row) -> rs.getString(1), topicId).stream().findFirst().orElseThrow(() -> validation("Chọn chủ đề đang hoạt động."));
        String bandLabel = db.query("SELECT label FROM onboarding_band WHERE band_id=? AND active=true",
                (rs, row) -> rs.getString(1), bandId).stream().findFirst().orElseThrow(() -> validation("Chọn nhóm band đang hoạt động."));
        return new Metadata(lessonId, title, topicId, topicLabel, bandId, bandLabel, objective);
    }

    private ObjectNode normalizeAdminLesson(JsonNode submitted, String existingLessonId) {
        ObjectNode lesson = object(submitted);
        if (lesson.path("lesson_id").asString("").isBlank()) {
            lesson.put("lesson_id", existingLessonId == null ? generatedId("ADM") : existingLessonId);
        }

        Map<String, String> itemIdsByHeadword = new LinkedHashMap<>();
        JsonNode vocabulary = lesson.path("vocabulary");
        if (vocabulary.isArray()) for (JsonNode value : vocabulary) {
            if (!(value instanceof ObjectNode item)) continue;
            String headword = item.path("headword").asString("").trim();
            String itemId = item.path("item_id").asString("").trim();
            if (itemId.isBlank()) {
                itemId = generatedId("VOC");
                item.put("item_id", itemId);
            }
            if (!headword.isBlank()) itemIdsByHeadword.put(normalize(headword), itemId);
            JsonNode forms = item.path("accepted_forms");
            if ((!forms.isArray() || forms.isEmpty()) && !headword.isBlank()) {
                ArrayNode accepted = json.createArrayNode();
                accepted.add(headword);
                item.set("accepted_forms", accepted);
            }
        }

        JsonNode listeningNode = lesson.path("listening");
        if (listeningNode instanceof ObjectNode listening) {
            String listeningAssetId = listening.path("audio_asset_id").asString("").trim();
            if (listeningAssetId.isBlank()) {
                listeningAssetId = generatedId("AUD");
                listening.put("audio_asset_id", listeningAssetId);
            }
            ArrayNode questions = listening.path("questions") instanceof ArrayNode array
                    ? array : json.createArrayNode();
            for (JsonNode value : questions) if (value instanceof ObjectNode question
                    && question.path("question_id").asString("").isBlank()) {
                question.put("question_id", generatedId("Q"));
            }
            listening.set("questions", questions);
            ensureAudioAsset(lesson, listeningAssetId);
        }

        JsonNode writing = lesson.path("writing");
        if (writing.isArray()) for (JsonNode value : writing) if (value instanceof ObjectNode prompt) {
            if (prompt.path("prompt_id").asString("").isBlank()) prompt.put("prompt_id", generatedId("WR"));
            String targetHeadword = prompt.path("target_item_headword").asString("").trim();
            if (!targetHeadword.isBlank()) {
                String targetId = itemIdsByHeadword.get(normalize(targetHeadword));
                if (targetId != null) prompt.put("target_item_id", targetId);
                prompt.remove("target_item_headword");
            }
            JsonNode forms = prompt.path("accepted_forms");
            if ((!forms.isArray() || forms.isEmpty()) && !prompt.path("target_item_id").asString("").isBlank()) {
                for (JsonNode item : vocabulary) if (item.path("item_id").asString("")
                        .equals(prompt.path("target_item_id").asString(""))) {
                    if (item.path("accepted_forms").isArray()) prompt.set("accepted_forms", item.path("accepted_forms").deepCopy());
                    break;
                }
            }
        }
        return lesson;
    }

    private void ensureAudioAsset(ObjectNode lesson, String assetId) {
        ArrayNode assets;
        if (lesson.path("audio_assets") instanceof ArrayNode existing) assets = existing;
        else {
            assets = json.createArrayNode();
            lesson.set("audio_assets", assets);
        }
        if (findAsset(lesson, assetId) != null) return;
        ObjectNode asset = json.createObjectNode();
        asset.put("asset_id", assetId);
        asset.put("source", "upload");
        asset.put("file_name", "");
        asset.putNull("file_url");
        asset.putNull("duration_seconds");
        asset.putNull("sample_rate_hz");
        asset.put("channels", 1);
        asset.put("approval_status", "pending");
        asset.put("status", "pending_review");
        assets.add(asset);
    }

    private static String generatedId(String prefix) {
        return prefix + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16).toUpperCase(Locale.ROOT);
    }

    private LessonRow row(UUID contentId) {
        List<LessonRow> rows = db.query("SELECT content_id,admin_entry_id,lesson_id,version,title,band_id,topic_id,status,payload::text,"
                        + "audio_relative_path,source_key FROM lesson_content WHERE content_id=?", (rs, row) -> new LessonRow(
                        rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getInt(4), rs.getString(5),
                        rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9), rs.getString(10), rs.getString(11)), contentId);
        if (rows.isEmpty()) throw notFound(); return rows.getFirst();
    }

    private void insertLesson(UUID contentId, UUID entryId, ObjectNode lesson, Metadata metadata, int version,
            String status, String sourceKey, String inheritedAudioPath) {
        String listeningAsset = lesson.path("listening").path("audio_asset_id").asString("");
        JsonNode listening = findAsset(lesson, listeningAsset);
        String audioPath = inheritedAudioPath;
        if (listening != null && listening.path("file_name").isTextual() && listening.path("file_name").asString().startsWith("@admin/"))
            audioPath = listening.path("file_name").asString();
        db.update("INSERT INTO lesson_content(content_id,source_key,lesson_id,version,title,band,band_id,topic,topic_id,status,"
                        + "payload,audio_relative_path,payload_checksum_sha256,admin_entry_id) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?,?::jsonb,?,?,?)",
                contentId, sourceKey, metadata.lessonId(), version, metadata.title(), metadata.bandLabel(), metadata.bandId(),
                metadata.topicLabel(), metadata.topicId(), status, lesson.toString(), audioPath,
                com.englishapp.server.auth.TokenCodec.sha256(lesson.toString()), entryId);
    }

    private void updateLessonRow(UUID contentId, ObjectNode lesson, Metadata metadata, String status, String priorAudioPath) {
        String listeningAsset = lesson.path("listening").path("audio_asset_id").asString("");
        JsonNode asset = findAsset(lesson, listeningAsset);
        String audioPath = priorAudioPath;
        if (asset != null && asset.path("file_name").asString("").startsWith("@admin/")) audioPath = asset.path("file_name").asString();
        db.update("UPDATE lesson_content SET lesson_id=?,title=?,band=?,band_id=?,topic=?,topic_id=?,status=?,payload=?::jsonb,"
                        + "audio_relative_path=?,payload_checksum_sha256=?,updated_at=now() WHERE content_id=?",
                metadata.lessonId(), metadata.title(), metadata.bandLabel(), metadata.bandId(), metadata.topicLabel(),
                metadata.topicId(), status, lesson.toString(), audioPath,
                com.englishapp.server.auth.TokenCodec.sha256(lesson.toString()), contentId);
    }

    private int maxVersion(UUID entryId) {
        Integer max = db.queryForObject("SELECT COALESCE(MAX(version),0) FROM lesson_content WHERE admin_entry_id=?", Integer.class, entryId);
        return max == null ? 0 : max;
    }
    private LessonRow draft(UUID contentId) {
        LessonRow row = row(contentId);
        if (!"draft".equals(row.status()) || row.entryId() == null) throw conflict("LESSON_DRAFT_REQUIRED", "Thao tác này yêu cầu bản nháp quản trị.");
        return row;
    }
    private ObjectNode object(JsonNode value) {
        if (!(value instanceof ObjectNode object)) throw validation("Nội dung lesson phải là JSON object.");
        return object.deepCopy();
    }
    private ObjectNode referencedAsset(ObjectNode lesson, String assetId) {
        if (assetId == null || assetId.isBlank() || findAsset(lesson, assetId) == null) throw notFound();
        return (ObjectNode) findAsset(lesson, assetId);
    }
    private static JsonNode findAsset(JsonNode lesson, String assetId) {
        JsonNode assets = lesson.path("audio_assets");
        if (assets.isArray()) for (JsonNode asset : assets)
            if (asset.path("asset_id").asString("").equals(assetId)) return asset;
        return null;
    }
    private static void updateAsset(ObjectNode asset, ContentMediaStorage.StoredMedia media, String source,
            String sourceText, String voice, UUID actor) {
        asset.put("file_name", media.relativePath()); asset.put("duration_seconds", media.durationSeconds());
        asset.put("sample_rate_hz", media.sampleRateHz()); asset.put("checksum_sha256", media.sha256());
        asset.put("source", source); asset.put("approval_status", "pending"); asset.put("status", "pending_review");
        if (sourceText != null) asset.put("source_text", sourceText);
        if (voice != null) asset.put("voice", voice);
        asset.remove("reviewed_by"); asset.remove("reviewed_at");
    }

    private void event(String kind, String topicId, UUID entryId, UUID contentId, String action,
            UUID actor, String reason, Map<String, Object> details) {
        db.update("INSERT INTO content_admin_event(entity_kind,topic_id,entry_id,content_id,action,actor_id,reason,details) "
                        + "VALUES (?,?,?,?,?,?,?,?::jsonb)", kind, topicId, entryId, contentId, action, actor, reason,
                json.valueToTree(details).toString());
    }

    private Map<String, Object> topic(UUID actor, String id) {
        return db.query("SELECT topic_id,label,description,sort_order,active,admin_managed,updated_at FROM onboarding_topic WHERE topic_id=?",
                (rs, row) -> {
                    Map<String, Object> item = new LinkedHashMap<>(); item.put("id", rs.getString(1)); item.put("label", rs.getString(2));
                    item.put("description", rs.getString(3)); item.put("sort_order", rs.getInt(4)); item.put("active", rs.getBoolean(5));
                    item.put("admin_managed", rs.getBoolean(6)); item.put("updated_at", rs.getTimestamp(7).toInstant().toString()); return item;
                }, id).stream().findFirst().orElseThrow(this::notFound);
    }
    private int affectedLearners(UUID contentId) {
        Integer count = db.queryForObject("SELECT count(DISTINCT user_id) FROM learning_attempt WHERE content_id=?", Integer.class, contentId);
        return count == null ? 0 : count;
    }

    private static void requireField(List<Map<String, String>> errors, String field, String value, int max) {
        if (value == null || value.isBlank()) add(errors, field, "Trường này là bắt buộc.");
        else if (value.length() > max) add(errors, field, "Vượt quá " + max + " ký tự.");
    }
    private static void add(List<Map<String, String>> errors, String field, String message) {
        errors.add(Map.of("field", field, "message", message));
    }
    @SuppressWarnings("unchecked")
    private static List<Map<String, String>> castErrors(Object value) { return (List<Map<String, String>>) value; }
    private static boolean containsText(JsonNode values, String expected) {
        if (values == null || !values.isArray()) return false;
        for (JsonNode value : values) if (normalize(value.asString("")).equals(normalize(expected))) return true;
        return false;
    }
    private static List<String> textValues(JsonNode values) {
        List<String> result = new ArrayList<>(); if (values != null && values.isArray()) values.forEach(v -> { if (v.isTextual()) result.add(v.asString()); });
        return result;
    }
    private static boolean containsPhrase(String haystack, String phrase) {
        if (phrase.isBlank()) return false;
        return Pattern.compile("(?<![a-z])" + Pattern.quote(phrase) + "(?![a-z])").matcher(haystack).find();
    }
    private static String normalize(String text) { return text == null ? "" : text.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT); }
    private static String topicId(String id) {
        String value = required(id, 32, "id");
        if (!value.matches("[a-z0-9]+(?:_[a-z0-9]+)*")) throw validation("Mã chủ đề chỉ dùng chữ thường, số và dấu gạch dưới.");
        return value;
    }
    private static String required(String value, int max, String field) {
        if (value == null || value.isBlank()) throw validation(field + " là bắt buộc.");
        String clean = value.trim(); if (clean.length() > max) throw validation(field + " tối đa " + max + " ký tự."); return clean;
    }
    private JsonNode read(String value) { try { return json.readTree(value); } catch (Exception e) { throw new IllegalStateException("Invalid lesson JSON", e); } }
    private static ApiFailure validation(String message) { return new ApiFailure("VALIDATION_ERROR", HttpStatus.BAD_REQUEST, message); }
    private static ApiFailure conflict(String code, String message) { return new ApiFailure(code, HttpStatus.CONFLICT, message); }
    private ApiFailure notFound() { return new ApiFailure("LESSON_NOT_FOUND", HttpStatus.NOT_FOUND, "Không tìm thấy nội dung."); }
}
