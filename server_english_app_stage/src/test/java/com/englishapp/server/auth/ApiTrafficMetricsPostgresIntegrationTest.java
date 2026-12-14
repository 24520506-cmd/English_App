package com.englishapp.server.auth;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.junit.jupiter.api.Assertions.assertEquals;

@EnabledIfEnvironmentVariable(named = "TEST_DATABASE_URL", matches = ".+")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApiTrafficMetricsPostgresIntegrationTest {
    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getenv("TEST_DATABASE_URL"));
        registry.add("spring.datasource.username", () -> System.getenv().getOrDefault("TEST_DATABASE_USER", "english_app"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("TEST_DATABASE_PASSWORD", ""));
    }

    @Autowired ApiTrafficMetricsService metrics;
    @Autowired JdbcTemplate db;

    @Test void persistsCompletedMinuteWithHttpStatusCountsAndDurations() {
        Instant bucket = Instant.parse("2000-01-01T00:00:00Z");
        metrics.record(bucket, 200, 11);
        metrics.record(bucket.plusSeconds(5), 422, 22);
        metrics.record(bucket.plusSeconds(10), 503, 33);
        metrics.flushCompletedMinutes(bucket.plusSeconds(60));

        var row = db.queryForMap("SELECT request_count,client_error_count,server_error_count,duration_total_ms,duration_max_ms "
                + "FROM admin_api_traffic_minute WHERE bucket_start=?",
                OffsetDateTime.ofInstant(bucket, ZoneOffset.UTC));
        assertEquals(3L, ((Number) row.get("request_count")).longValue());
        assertEquals(1L, ((Number) row.get("client_error_count")).longValue());
        assertEquals(1L, ((Number) row.get("server_error_count")).longValue());
        assertEquals(66L, ((Number) row.get("duration_total_ms")).longValue());
        assertEquals(33L, ((Number) row.get("duration_max_ms")).longValue());
    }
}
