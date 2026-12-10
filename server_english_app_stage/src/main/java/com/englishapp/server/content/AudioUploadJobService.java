package com.englishapp.server.content;

import com.englishapp.server.auth.ApiFailure;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.ObjectMapper;

@Service
public class AudioUploadJobService {
    private static final int MAX_ATTEMPTS = 3;
    private final JdbcTemplate db;
    private final ContentAdminService content;
    private final ContentMediaStorage media;
    private final ObjectMapper json;
    private final TransactionTemplate transactions;
    private final int maxConcurrent;

    public AudioUploadJobService(JdbcTemplate db, ContentAdminService content, ContentMediaStorage media,
            ObjectMapper json, TransactionTemplate transactions,
            @org.springframework.beans.factory.annotation.Value("${app.audio-upload.max-concurrent:2}") int maxConcurrent) {
        this.db = db;
        this.content = content;
        this.media = media;
        this.json = json;
        this.transactions = transactions;
        this.maxConcurrent = Math.max(1, maxConcurrent);
    }

    public Map<String, Object> enqueue(UUID actor, UUID contentId, String assetId, MultipartFile file) {
        content.ensureAudioUploadTarget(contentId, assetId);
        UUID stagedId = media.stageUpload(file);
        try {
            UUID jobId = db.queryForObject("INSERT INTO audio_upload_job(job_id,actor_id,content_id,asset_id,staged_upload_id) "
                    + "VALUES (?,?,?,?,?) RETURNING job_id", UUID.class, UUID.randomUUID(), actor, contentId, assetId, stagedId);
            return Map.of("job_id", jobId.toString(), "status", "queued");
        } catch (RuntimeException failure) {
            media.deleteStagedUpload(stagedId);
            throw failure;
        }
    }

    public Map<String, Object> get(UUID jobId) {
        return db.query("SELECT job_id,status,attempt_count,created_at,started_at,completed_at,error_code,result::text "
                        + "FROM audio_upload_job WHERE job_id=?", (rs, row) -> {
                    Map<String, Object> result = new LinkedHashMap<>();
                    result.put("job_id", rs.getObject(1).toString());
                    result.put("status", rs.getString(2));
                    result.put("attempt_count", rs.getInt(3));
                    result.put("created_at", rs.getTimestamp(4).toInstant().toString());
                    result.put("started_at", instant(rs.getTimestamp(5)));
                    result.put("completed_at", instant(rs.getTimestamp(6)));
                    result.put("error_code", rs.getString(7));
                    String body = rs.getString(8);
                    result.put("result", body == null ? null : read(body));
                    return result;
                }, jobId).stream().findFirst().orElseThrow(() -> new ApiFailure("AUDIO_UPLOAD_JOB_NOT_FOUND",
                HttpStatus.NOT_FOUND, "Không tìm thấy yêu cầu xử lý audio."));
    }

    @Scheduled(fixedDelayString = "${app.audio-upload.poll-ms:2000}")
    void processNext() {
        Job job = claim();
        if (job == null) return;
        try {
            Path staged = media.stagedUpload(job.stagedUploadId());
            Map<String, Object> result = content.processAudioUpload(job.actorId(), job.contentId(), job.assetId(), staged);
            db.update("UPDATE audio_upload_job SET status='succeeded',completed_at=now(),lease_until=NULL,result=?::jsonb,error_code=NULL "
                    + "WHERE job_id=?", write(result), job.jobId());
            media.deleteStagedUpload(job.stagedUploadId());
        } catch (Exception failure) {
            retryOrFail(job, failure);
        }
    }

    private Job claim() {
        return transactions.execute(status -> {
            // Serialize slot allocation across application instances.
            db.queryForList("SELECT pg_advisory_xact_lock(1935897201, 1)");
            Integer active = db.queryForObject("SELECT count(*) FROM audio_upload_job "
                    + "WHERE status='processing' AND lease_until>now()", Integer.class);
            if (active != null && active >= maxConcurrent) return null;
            List<Job> jobs = db.query("WITH candidate AS (SELECT job_id FROM audio_upload_job "
                            + "WHERE (status='queued' AND next_attempt_at<=now()) OR (status='processing' AND lease_until<now()) "
                            + "ORDER BY next_attempt_at,created_at FOR UPDATE SKIP LOCKED LIMIT 1) "
                            + "UPDATE audio_upload_job j SET status='processing',attempt_count=attempt_count+1,started_at=COALESCE(started_at,now()), "
                            + "lease_until=now()+interval '3 minutes' FROM candidate c WHERE j.job_id=c.job_id "
                            + "RETURNING j.job_id,j.actor_id,j.content_id,j.asset_id,j.staged_upload_id,j.attempt_count",
                    (rs, row) -> new Job(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                            rs.getObject(3, UUID.class), rs.getString(4), rs.getObject(5, UUID.class), rs.getInt(6)));
            return jobs.isEmpty() ? null : jobs.getFirst();
        });
    }

    private void retryOrFail(Job job, Exception failure) {
        String code = failure instanceof ApiFailure apiFailure ? apiFailure.code() : "AUDIO_UPLOAD_PROCESSING_FAILED";
        boolean retryable = !(failure instanceof ApiFailure apiFailure)
                || apiFailure.status().is5xxServerError() || apiFailure.status() == HttpStatus.TOO_MANY_REQUESTS;
        if (!retryable || job.attemptCount() >= MAX_ATTEMPTS) {
            db.update("UPDATE audio_upload_job SET status='failed',completed_at=now(),lease_until=NULL,error_code=? WHERE job_id=?",
                    code, job.jobId());
            media.deleteStagedUpload(job.stagedUploadId());
            return;
        }
        int delaySeconds = job.attemptCount() == 1 ? 30 : 120;
        db.update("UPDATE audio_upload_job SET status='queued',next_attempt_at=now()+(? * interval '1 second'), "
                        + "lease_until=NULL,error_code=? WHERE job_id=?", delaySeconds, code, job.jobId());
    }

    private String write(Object value) {
        try { return json.writeValueAsString(value); }
        catch (Exception failure) { throw new IllegalStateException("Could not serialize audio upload result", failure); }
    }

    private Object read(String source) {
        try { return json.readTree(source); }
        catch (Exception invalid) { return null; }
    }

    private static String instant(Timestamp value) { return value == null ? null : value.toInstant().toString(); }

    private record Job(UUID jobId, UUID actorId, UUID contentId, String assetId, UUID stagedUploadId, int attemptCount) { }
}
