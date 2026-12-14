CREATE TABLE admin_api_traffic_minute (
    bucket_start TIMESTAMPTZ PRIMARY KEY,
    request_count BIGINT NOT NULL DEFAULT 0 CHECK (request_count >= 0),
    client_error_count BIGINT NOT NULL DEFAULT 0 CHECK (client_error_count >= 0),
    server_error_count BIGINT NOT NULL DEFAULT 0 CHECK (server_error_count >= 0),
    duration_total_ms BIGINT NOT NULL DEFAULT 0 CHECK (duration_total_ms >= 0),
    duration_max_ms BIGINT NOT NULL DEFAULT 0 CHECK (duration_max_ms >= 0)
);
