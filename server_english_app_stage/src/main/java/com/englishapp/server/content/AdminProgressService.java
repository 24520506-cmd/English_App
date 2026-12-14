package com.englishapp.server.content;

import com.englishapp.server.auth.ApiFailure;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AdminProgressService {
    private final JdbcTemplate db;
    public AdminProgressService(JdbcTemplate db) { this.db = db; }

    public Map<String, Object> reports(String status, PageWindow window) {
        if (status != null && !List.of("open", "hidden", "dismissed").contains(status)) throw invalid("status không hợp lệ.");
        List<Map<String, Object>> items = db.query("SELECT r.report_id,r.profile_id,r.reporter_user_id,r.reported_name,r.reason,"
                + "r.details,r.status,r.reviewed_by,r.reviewed_at,r.review_note,r.created_at,p.public_alias,p.hidden_by_admin "
                + "FROM public_name_report r JOIN public_ranking_profile p ON p.profile_id=r.profile_id "
                + "WHERE (?::varchar IS NULL OR r.status=?::varchar) ORDER BY r.created_at,r.report_id LIMIT ? OFFSET ?", (rs, row) -> {
                    Map<String, Object> item = new LinkedHashMap<>(); item.put("report_id", rs.getObject(1).toString());
                    item.put("public_profile_id", rs.getObject(2).toString()); item.put("reporter_user_id", rs.getObject(3).toString());
                    item.put("reported_name", rs.getString(4)); item.put("reason", rs.getString(5)); item.put("details", rs.getString(6));
                    item.put("status", rs.getString(7)); item.put("reviewed_by", rs.getObject(8) == null ? null : rs.getObject(8).toString());
                    item.put("reviewed_at", rs.getTimestamp(9) == null ? null : rs.getTimestamp(9).toInstant().toString());
                    item.put("review_note", rs.getString(10)); item.put("created_at", rs.getTimestamp(11).toInstant().toString());
                    item.put("public_alias", rs.getString(12)); item.put("hidden_by_admin", rs.getBoolean(13)); return item;
                }, status, status, window.size(), window.offset());
        Long total = db.queryForObject("SELECT count(*) FROM public_name_report r "
                        + "WHERE (?::varchar IS NULL OR r.status=?::varchar)", Long.class, status, status);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("reports", items);
        response.put("pagination", window.metadata(total == null ? 0 : total));
        return response;
    }

    @Transactional
    public Map<String, Object> resolveReport(UUID adminId, UUID reportId, String action, String note) {
        if (!List.of("hide", "dismiss").contains(action)) throw invalid("action chỉ nhận hide hoặc dismiss.");
        if (note != null && note.length() > 500) throw invalid("Ghi chú tối đa 500 ký tự.");
        List<UUID> profiles = db.query("SELECT profile_id FROM public_name_report WHERE report_id=? AND status='open' FOR UPDATE",
                (rs, row) -> rs.getObject(1, UUID.class), reportId);
        if (profiles.isEmpty()) throw notFound();
        UUID profileId = profiles.getFirst(); String cleanNote = note == null || note.isBlank() ? null : note.trim();
        if (action.equals("hide")) setHidden(adminId, profileId, true, cleanNote);
        db.update("UPDATE public_name_report SET status=?,reviewed_by=?,reviewed_at=now(),review_note=? WHERE report_id=?",
                action.equals("hide") ? "hidden" : "dismissed", adminId, cleanNote, reportId);
        if (action.equals("dismiss")) db.update("INSERT INTO public_name_moderation_event(profile_id,actor_id,action,reason) VALUES (?,?,'report_dismissed',?)",
                profileId, adminId, cleanNote);
        return Map.of("report_id", reportId.toString(), "status", action.equals("hide") ? "hidden" : "dismissed");
    }

    @Transactional
    public Map<String, Object> visibility(UUID adminId, UUID profileId, boolean hidden, String reason) {
        if (reason != null && reason.length() > 500) throw invalid("Lý do tối đa 500 ký tự.");
        List<UUID> exists = db.query("SELECT profile_id FROM public_ranking_profile WHERE profile_id=? FOR UPDATE",
                (rs, row) -> rs.getObject(1, UUID.class), profileId);
        if (exists.isEmpty()) throw notFound();
        setHidden(adminId, profileId, hidden, reason == null || reason.isBlank() ? null : reason.trim());
        return Map.of("public_profile_id", profileId.toString(), "hidden", hidden);
    }

    public Map<String, Object> anomalies(String type, int limit) {
        if (limit < 1 || limit > 500) throw invalid("limit phải từ 1 đến 500.");
        if (!List.of("all", "completion_too_fast", "timezone").contains(type)) throw invalid("type không hợp lệ.");
        List<Map<String, Object>> results = new java.util.ArrayList<>();
        if (type.equals("all") || type.equals("completion_too_fast")) results.addAll(db.query("SELECT f.flag_id,f.attempt_id,a.user_id,u.username,a.content_id,"
                + "lc.title,f.observed_seconds,f.threshold_seconds,f.rule_version,f.created_at FROM lesson_completion_flag f "
                + "JOIN learning_attempt a ON a.attempt_id=f.attempt_id JOIN app_user u ON u.user_id=a.user_id "
                + "JOIN lesson_content lc ON lc.content_id=a.content_id ORDER BY f.created_at DESC LIMIT ?", (rs, row) -> {
                    Map<String, Object> item = new LinkedHashMap<>(); item.put("type", "completion_too_fast");
                    item.put("flag_id", rs.getObject(1).toString()); item.put("attempt_id", rs.getObject(2).toString());
                    item.put("user_id", rs.getObject(3).toString()); item.put("username", rs.getString(4));
                    item.put("content_id", rs.getObject(5).toString()); item.put("lesson_title", rs.getString(6));
                    item.put("observed_seconds", rs.getInt(7)); item.put("threshold_seconds", rs.getInt(8));
                    item.put("rule_version", rs.getInt(9)); item.put("created_at", rs.getTimestamp(10).toInstant().toString()); return item;
                }, limit));
        if (type.equals("all") || type.equals("timezone")) results.addAll(db.query("SELECT c.change_id,c.user_id,u.username,c.timezone_id,"
                + "c.utc_offset_seconds,c.flag_reason,c.validation_flag,c.changed_at FROM learner_timezone_change c "
                + "JOIN app_user u ON u.user_id=c.user_id WHERE c.validation_flag=true OR (SELECT count(DISTINCT recent.timezone_id) FROM learner_timezone_change recent "
                + "WHERE recent.user_id=c.user_id AND recent.validation_flag=false AND recent.changed_at>=c.changed_at-interval '7 days' "
                + "AND recent.changed_at<=c.changed_at)>2 ORDER BY c.changed_at DESC LIMIT ?", (rs, row) -> {
                    Map<String, Object> item = new LinkedHashMap<>(); item.put("type", "timezone_change");
                    item.put("flag_id", rs.getObject(1).toString()); item.put("user_id", rs.getObject(2).toString());
                    item.put("username", rs.getString(3)); item.put("attempt_id", null); item.put("timezone_id", rs.getString(4));
                    item.put("utc_offset_seconds", rs.getInt(5)); item.put("reason", rs.getString(6));
                    item.put("validation_flag", rs.getBoolean(7)); item.put("threshold_distinct_zones", 2); item.put("window_days", 7);
                    item.put("created_at", rs.getTimestamp(8).toInstant().toString()); return item;
                }, limit));
        return Map.of("flags", results);
    }

    private void setHidden(UUID adminId, UUID profileId, boolean hidden, String reason) {
        if (hidden) db.update("UPDATE public_ranking_profile SET hidden_by_admin=true,hidden_by=?,hidden_at=now(),visibility_reason=?,updated_at=now() WHERE profile_id=?",
                adminId, reason, profileId);
        else db.update("UPDATE public_ranking_profile SET hidden_by_admin=false,hidden_by=NULL,hidden_at=NULL,visibility_reason=NULL,updated_at=now() WHERE profile_id=?",
                profileId);
        db.update("INSERT INTO public_name_moderation_event(profile_id,actor_id,action,reason) VALUES (?,?,?,?)",
                profileId, adminId, hidden ? "hidden" : "unhidden", reason);
    }
    private static ApiFailure invalid(String message) { return new ApiFailure("VALIDATION_ERROR", HttpStatus.BAD_REQUEST, message); }
    private static ApiFailure notFound() { return new ApiFailure("PUBLIC_PROFILE_NOT_FOUND", HttpStatus.NOT_FOUND, "Không tìm thấy mục quản trị."); }
}
