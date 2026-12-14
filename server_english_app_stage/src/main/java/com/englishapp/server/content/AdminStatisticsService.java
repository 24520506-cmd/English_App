package com.englishapp.server.content;

import java.sql.Date;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class AdminStatisticsService {
    private final JdbcTemplate db;

    public AdminStatisticsService(JdbcTemplate db) {
        this.db = db;
    }

    public Map<String, Object> overview(LocalDate from, LocalDate to) {
        Map<String, Object> totals = db.queryForMap("""
                SELECT
                  (SELECT count(*) FROM app_user WHERE role='learner') AS learner_count,
                  (SELECT count(*) FROM app_user WHERE role='learner'
                    AND created_at >= (?::date::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh')
                    AND created_at < ((?::date + 1)::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh')) AS new_learners,
                  (SELECT count(DISTINCT user_id) FROM learning_attempt
                    WHERE started_at >= (?::date::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh')
                    AND started_at < ((?::date + 1)::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh')) AS active_learners,
                  (SELECT count(*) FROM learning_attempt
                    WHERE started_at >= (?::date::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh')
                    AND started_at < ((?::date + 1)::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh')) AS attempts_started,
                  (SELECT count(*) FROM learning_attempt WHERE status='completed'
                    AND completed_at >= (?::date::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh')
                    AND completed_at < ((?::date + 1)::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh')) AS attempts_completed,
                  (SELECT count(*) FROM lesson_content WHERE status='published') AS published_lessons,
                  (SELECT count(*) FROM lesson_content WHERE status='draft') AS draft_lessons,
                  (SELECT count(DISTINCT topic) FROM lesson_content WHERE topic IS NOT NULL AND btrim(topic)<>'') AS topics,
                  (SELECT count(*) FROM public_name_report WHERE status='open') AS open_reports,
                  (SELECT count(*) FROM lesson_completion_flag
                    WHERE created_at >= (?::date::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh')
                    AND created_at < ((?::date + 1)::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh')) AS anomaly_flags,
                  (SELECT COALESCE(sum(request_count),0) FROM admin_api_traffic_minute
                    WHERE bucket_start >= (?::date::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh')
                    AND bucket_start < ((?::date + 1)::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh')) AS api_requests,
                  (SELECT COALESCE(sum(client_error_count),0) FROM admin_api_traffic_minute
                    WHERE bucket_start >= (?::date::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh')
                    AND bucket_start < ((?::date + 1)::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh')) AS api_client_errors,
                  (SELECT COALESCE(sum(server_error_count),0) FROM admin_api_traffic_minute
                    WHERE bucket_start >= (?::date::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh')
                    AND bucket_start < ((?::date + 1)::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh')) AS api_server_errors,
                  (SELECT CASE WHEN COALESCE(sum(request_count),0)=0 THEN 0 ELSE
                    round(sum(duration_total_ms)::numeric / sum(request_count),1) END FROM admin_api_traffic_minute
                    WHERE bucket_start >= (?::date::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh')
                    AND bucket_start < ((?::date + 1)::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh')) AS api_avg_duration_ms
                """, from, to, from, to, from, to, from, to, from, to,
                from, to, from, to, from, to, from, to);

        long started = ((Number) totals.get("attempts_started")).longValue();
        long completed = ((Number) totals.get("attempts_completed")).longValue();
        totals.put("completion_rate", started == 0 ? 0.0 : Math.round(completed * 1000.0 / started) / 10.0);

        List<Map<String, Object>> daily = db.query("""
                WITH days AS (
                  SELECT generate_series(?::date, ?::date, interval '1 day')::date AS day
                ), activity AS (
                  SELECT (started_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date AS day, count(*) AS attempts_started,
                         count(DISTINCT user_id) AS active_learners
                  FROM learning_attempt
                  WHERE started_at >= (?::date::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh')
                    AND started_at < ((?::date + 1)::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh')
                  GROUP BY (started_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date
                ), completions AS (
                  SELECT (completed_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date AS day, count(*) AS attempts_completed
                  FROM learning_attempt
                  WHERE status='completed'
                    AND completed_at >= (?::date::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh')
                    AND completed_at < ((?::date + 1)::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh')
                  GROUP BY (completed_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date
                ), traffic AS (
                  SELECT (bucket_start AT TIME ZONE 'Asia/Ho_Chi_Minh')::date AS day,
                         sum(request_count) AS api_requests,
                         sum(client_error_count) AS api_client_errors,
                         sum(server_error_count) AS api_server_errors
                  FROM admin_api_traffic_minute
                  WHERE bucket_start >= (?::date::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh')
                    AND bucket_start < ((?::date + 1)::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh')
                  GROUP BY (bucket_start AT TIME ZONE 'Asia/Ho_Chi_Minh')::date
                )
                SELECT days.day, COALESCE(activity.attempts_started,0) AS attempts_started,
                       COALESCE(completions.attempts_completed,0) AS attempts_completed,
                       COALESCE(activity.active_learners,0) AS active_learners,
                       COALESCE(traffic.api_requests,0) AS api_requests,
                       COALESCE(traffic.api_client_errors,0) AS api_client_errors,
                       COALESCE(traffic.api_server_errors,0) AS api_server_errors
                FROM days LEFT JOIN activity USING(day) LEFT JOIN completions USING(day) LEFT JOIN traffic USING(day)
                ORDER BY days.day
                """, (rs, row) -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    Date day = rs.getDate("day");
                    item.put("date", day.toLocalDate().toString());
                    item.put("attempts_started", rs.getLong("attempts_started"));
                    item.put("attempts_completed", rs.getLong("attempts_completed"));
                    item.put("active_learners", rs.getLong("active_learners"));
                    item.put("api_requests", rs.getLong("api_requests"));
                    item.put("api_client_errors", rs.getLong("api_client_errors"));
                    item.put("api_server_errors", rs.getLong("api_server_errors"));
                    return item;
                }, from, to, from, to, from, to, from, to);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("from", from.toString());
        result.put("to", to.toString());
        result.put("totals", totals);
        result.put("daily", daily);
        return result;
    }
}
