package com.englishapp.server.auth;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ApiTrafficMetricsService {
    private static final Logger log = LoggerFactory.getLogger(ApiTrafficMetricsService.class);
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final Object lock = new Object();
    private final Map<Instant, Bucket> pending = new HashMap<>();

    public ApiTrafficMetricsService(JdbcTemplate db, org.springframework.transaction.PlatformTransactionManager transactionManager) {
        this.db = db;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    public void record(int status, long durationMillis) {
        record(Instant.now(), status, durationMillis);
    }

    void record(Instant occurredAt, int status, long durationMillis) {
        Instant minute = occurredAt.truncatedTo(ChronoUnit.MINUTES);
        synchronized (lock) {
            pending.computeIfAbsent(minute, ignored -> new Bucket()).add(status, Math.max(0, durationMillis));
        }
    }

    @Scheduled(fixedDelay = 15000)
    public void flushCompletedMinutes() {
        flushCompletedMinutes(Instant.now().truncatedTo(ChronoUnit.MINUTES));
    }

    void flushCompletedMinutes(Instant currentMinute) {
        Map<Instant, Bucket> completed = new HashMap<>();
        synchronized (lock) {
            pending.entrySet().removeIf(entry -> {
                if (entry.getKey().isBefore(currentMinute)) {
                    completed.put(entry.getKey(), entry.getValue());
                    return true;
                }
                return false;
            });
        }
        if (completed.isEmpty()) return;
        try {
            transaction.executeWithoutResult(status -> {
                for (var entry : completed.entrySet()) {
                    Bucket bucket = entry.getValue();
                    db.update("INSERT INTO admin_api_traffic_minute(bucket_start,request_count,client_error_count,"
                                    + "server_error_count,duration_total_ms,duration_max_ms) VALUES (?,?,?,?,?,?) "
                                    + "ON CONFLICT(bucket_start) DO UPDATE SET "
                                    + "request_count=admin_api_traffic_minute.request_count+EXCLUDED.request_count, "
                                    + "client_error_count=admin_api_traffic_minute.client_error_count+EXCLUDED.client_error_count, "
                                    + "server_error_count=admin_api_traffic_minute.server_error_count+EXCLUDED.server_error_count, "
                                    + "duration_total_ms=admin_api_traffic_minute.duration_total_ms+EXCLUDED.duration_total_ms, "
                                    + "duration_max_ms=GREATEST(admin_api_traffic_minute.duration_max_ms,EXCLUDED.duration_max_ms)",
                            OffsetDateTime.ofInstant(entry.getKey(), ZoneOffset.UTC), bucket.requests, bucket.clientErrors, bucket.serverErrors,
                            bucket.durationTotalMs, bucket.durationMaxMs);
                }
            });
        } catch (RuntimeException failure) {
            synchronized (lock) {
                completed.forEach((minute, bucket) -> pending.merge(minute, bucket, Bucket::merge));
            }
            log.warn("Could not persist API traffic metrics; will retry", failure);
        }
    }

    private static final class Bucket {
        private long requests;
        private long clientErrors;
        private long serverErrors;
        private long durationTotalMs;
        private long durationMaxMs;

        private void add(int status, long durationMillis) {
            requests++;
            if (status >= 500) serverErrors++;
            else if (status >= 400) clientErrors++;
            durationTotalMs += durationMillis;
            durationMaxMs = Math.max(durationMaxMs, durationMillis);
        }

        private static Bucket merge(Bucket left, Bucket right) {
            left.requests += right.requests;
            left.clientErrors += right.clientErrors;
            left.serverErrors += right.serverErrors;
            left.durationTotalMs += right.durationTotalMs;
            left.durationMaxMs = Math.max(left.durationMaxMs, right.durationMaxMs);
            return left;
        }
    }
}
