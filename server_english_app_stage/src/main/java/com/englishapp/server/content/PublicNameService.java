package com.englishapp.server.content;

import com.englishapp.server.auth.ApiFailure;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PublicNameService {
    private static final Duration RENAME_INTERVAL = Duration.ofHours(720);
    private static final int REPORT_HOURLY_LIMIT = 5;
    private static final Pattern EMAIL = Pattern.compile("(?i)(?<![\\w.+-])[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}(?![\\w.-])");
    private static final Pattern PHONE = Pattern.compile("(?<!\\w)(?:\\+?\\d[\\d\\s().-]{6,}\\d)(?!\\w)");
    private final JdbcTemplate db;
    private final ProgressService progress;
    private record ReportTarget(UUID userId, String reportedName) { }

    public PublicNameService(JdbcTemplate db, ProgressService progress) { this.db = db; this.progress = progress; }

    public Map<String, Object> profile(UUID userId) { return progress.profile(userId); }

    @Transactional
    public Map<String, Object> update(UUID userId, String requestedName) {
        progress.profile(userId);
        Map<String, Object> current = profileForUpdate(userId);
        String currentName = (String) current.get("display_name");
        String name = normalize(requestedName);
        if (name != null && name.equals(currentName)) return profile(userId);
        if (name != null) validate(name);
        Instant now = Instant.now();
        Instant initialNameSet = (Instant) current.get("first_name_set_at");
        Instant lastChange = (Instant) current.get("last_name_change_at");
        Instant cooldownFrom = lastChange == null ? initialNameSet : lastChange;
        if (cooldownFrom != null) {
            Instant next = cooldownFrom.plus(RENAME_INTERVAL);
            if (now.isBefore(next)) throw new PublicNameCooldownFailure(next);
        }
        boolean firstSet = initialNameSet == null && name != null;
        db.update("UPDATE public_ranking_profile SET display_name=?,first_name_set_at=COALESCE(first_name_set_at,?), "
                        + "last_name_change_at=CASE WHEN first_name_set_at IS NULL THEN NULL ELSE ? END,updated_at=now() WHERE user_id=?",
                name, firstSet ? java.sql.Timestamp.from(now) : null,
                initialNameSet == null ? null : java.sql.Timestamp.from(now), userId);
        return profile(userId);
    }

    @Transactional
    public Map<String, Object> report(UUID reporter, String publicProfileId, String reason, String details) {
        UUID profileId;
        try { profileId = UUID.fromString(publicProfileId); }
        catch (RuntimeException invalid) { throw notFound(); }
        if (reason == null || !List.of("inappropriate", "impersonation", "personal_information", "other").contains(reason))
            throw invalid("Chọn một lý do báo cáo hợp lệ.");
        if (details != null && details.length() > 500) throw invalid("Chi tiết tối đa 500 ký tự.");
        ReportTarget target = db.query("SELECT profile.user_id, CASE WHEN profile.hidden_by_admin THEN profile.public_alias ELSE account.username END " +
                        "FROM public_ranking_profile profile JOIN app_user account ON account.user_id=profile.user_id WHERE profile.profile_id=?",
                (rs, row) -> new ReportTarget(rs.getObject(1, UUID.class), rs.getString(2)), profileId)
                .stream().findFirst().orElseThrow(PublicNameService::notFound);
        if (target.userId().equals(reporter)) throw invalid("Không thể báo cáo tên công khai của chính bạn.");
        db.queryForObject("SELECT user_id FROM app_user WHERE user_id=? FOR UPDATE", UUID.class, reporter);
        UUID open = db.query("SELECT report_id FROM public_name_report WHERE profile_id=? AND reporter_user_id=? AND status='open'",
                (rs, row) -> rs.getObject(1, UUID.class), profileId, reporter).stream().findFirst().orElse(null);
        if (open != null) return Map.of("report_id", open.toString(), "status", "open", "created", false);
        Integer recentReports = db.queryForObject("SELECT count(*) FROM public_name_report "
                + "WHERE reporter_user_id=? AND created_at>=now()-interval '1 hour'", Integer.class, reporter);
        if (recentReports != null && recentReports >= REPORT_HOURLY_LIMIT)
            throw new ApiFailure("PUBLIC_NAME_REPORT_RATE_LIMITED", HttpStatus.TOO_MANY_REQUESTS,
                    "Đã đạt giới hạn báo cáo tên công khai trong giờ vừa qua.");
        List<UUID> inserted = db.query("INSERT INTO public_name_report(profile_id,reporter_user_id,reported_name,reason,details) "
                        + "VALUES (?,?,?,?,?) ON CONFLICT(profile_id,reporter_user_id) WHERE status='open' DO NOTHING RETURNING report_id",
                (rs, row) -> rs.getObject(1, UUID.class), profileId, reporter, target.reportedName(), reason, clean(details));
        if (!inserted.isEmpty()) return Map.of("report_id", inserted.getFirst().toString(), "status", "open", "created", true);
        UUID reportId = db.queryForObject("SELECT report_id FROM public_name_report WHERE profile_id=? AND reporter_user_id=? AND status='open'",
                UUID.class, profileId, reporter);
        return Map.of("report_id", reportId.toString(), "status", "open", "created", false);
    }

    private Map<String, Object> profileForUpdate(UUID userId) {
        return db.queryForObject("SELECT profile_id,public_alias,display_name,first_name_set_at,last_name_change_at,hidden_by_admin "
                + "FROM public_ranking_profile WHERE user_id=? FOR UPDATE", (rs, row) -> {
                    Map<String, Object> map = new LinkedHashMap<>(); map.put("public_profile_id", rs.getObject(1).toString());
                    map.put("public_alias", rs.getString(2)); map.put("display_name", rs.getString(3));
                    map.put("first_name_set_at", rs.getTimestamp(4) == null ? null : rs.getTimestamp(4).toInstant());
                    map.put("last_name_change_at", rs.getTimestamp(5) == null ? null : rs.getTimestamp(5).toInstant());
                    map.put("hidden_by_admin", rs.getBoolean(6)); return map;
                }, userId);
    }

    private void validate(String name) {
        int length = name.codePointCount(0, name.length());
        if (length < 2 || length > 30) throw invalid("Tên công khai cần từ 2 đến 30 ký tự.");
        if (name.contains("<") || name.contains(">") || name.codePoints().anyMatch(Character::isISOControl))
            throw invalid("Tên không được chứa markup hoặc ký tự điều khiển.");
        if (EMAIL.matcher(name).find() || PHONE.matcher(name).find()) throw invalid("Tên không được chứa email hoặc số điện thoại.");
        String normalized = name.toLowerCase(java.util.Locale.ROOT);
        List<String> blocked = db.query("SELECT term FROM public_name_blocked_term WHERE active=true", (rs, row) -> rs.getString(1));
        if (blocked.stream().anyMatch(term -> normalized.contains(term.toLowerCase(java.util.Locale.ROOT))))
            throw invalid("Tên công khai chứa từ không được phép.");
    }

    private static String normalize(String value) {
        if (value == null || value.isBlank()) return null;
        return value.trim().replaceAll("\\s+", " ");
    }
    private static String clean(String value) { return value == null || value.isBlank() ? null : value.trim(); }
    private static ApiFailure invalid(String message) { return new ApiFailure("VALIDATION_ERROR", HttpStatus.BAD_REQUEST, message); }
    private static ApiFailure notFound() { return new ApiFailure("PUBLIC_PROFILE_NOT_FOUND", HttpStatus.NOT_FOUND, "Không tìm thấy hồ sơ công khai."); }
}
