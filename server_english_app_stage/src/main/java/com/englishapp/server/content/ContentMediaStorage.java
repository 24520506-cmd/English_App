package com.englishapp.server.content;

import com.englishapp.server.auth.ApiFailure;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.ResponseTransformer;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

@Component
public class ContentMediaStorage {
    private static final long MAX_AUDIO_BYTES = 20L * 1024 * 1024;
    private final Path contentRoot;
    private final Path adminRoot;
    private final String provider;
    private final String bucket;
    private final String cdnBaseUrl;
    private final S3Client s3;

    public ContentMediaStorage(@Value("${app.content.data-dir:}") String contentDir,
            @Value("${app.content.admin-media-dir:}") String adminDir,
            @Value("${app.content.storage-provider:local}") String provider,
            @Value("${app.content.s3.bucket:}") String bucket,
            @Value("${app.content.cdn-base-url:}") String cdnBaseUrl,
            ObjectProvider<S3Client> s3ClientProvider) {
        this.contentRoot = root(contentDir);
        this.adminRoot = root(adminDir);
        this.provider = provider == null ? "local" : provider.trim().toLowerCase(java.util.Locale.ROOT);
        this.bucket = bucket == null ? "" : bucket.trim();
        this.cdnBaseUrl = cdnBaseUrl == null ? "" : cdnBaseUrl.trim().replaceAll("/+$", "");
        this.s3 = s3ClientProvider.getIfAvailable();
        if ("s3".equals(this.provider) && (this.s3 == null || this.bucket.isBlank()))
            throw new IllegalStateException("S3 storage requires CONTENT_S3_BUCKET and a configured S3 client");
        if (!"s3".equals(this.provider) && !"local".equals(this.provider))
            throw new IllegalStateException("CONTENT_STORAGE_PROVIDER must be local or s3");
    }

    public record StoredMedia(String relativePath, double durationSeconds, int sampleRateHz, String sha256, long sizeBytes) { }

    public UUID stageUpload(MultipartFile file) {
        if (file == null || file.isEmpty() || file.getSize() > MAX_AUDIO_BYTES)
            throw validation("Audio bắt buộc và không được vượt quá 20 MB.");
        if (adminRoot == null) throw new ApiFailure("ADMIN_MEDIA_NOT_CONFIGURED", HttpStatus.SERVICE_UNAVAILABLE,
                "Kho audio quản trị chưa được cấu hình.");
        UUID id = UUID.randomUUID();
        Path stagingRoot = adminRoot.resolve(".staging").normalize();
        Path target = stagingRoot.resolve(id + ".upload").normalize();
        if (!target.startsWith(stagingRoot)) throw validation("Đường dẫn audio không hợp lệ.");
        try {
            Files.createDirectories(stagingRoot);
            file.transferTo(target);
            return id;
        } catch (Exception failure) {
            try { Files.deleteIfExists(target); } catch (IOException ignored) { }
            throw new ApiFailure("AUDIO_STORAGE_FAILED", HttpStatus.INTERNAL_SERVER_ERROR, "Không thể nhận tệp audio.");
        }
    }

    public Path stagedUpload(UUID id) {
        if (adminRoot == null) throw unavailable();
        Path stagingRoot = adminRoot.resolve(".staging").normalize();
        Path path = stagingRoot.resolve(id + ".upload").normalize();
        if (!path.startsWith(stagingRoot) || !Files.isRegularFile(path))
            throw new ApiFailure("AUDIO_UPLOAD_NOT_AVAILABLE", HttpStatus.NOT_FOUND, "Không tìm thấy tệp audio đang chờ xử lý.");
        return path;
    }

    public void deleteStagedUpload(UUID id) {
        if (adminRoot == null) return;
        try { Files.deleteIfExists(adminRoot.resolve(".staging").resolve(id + ".upload").normalize()); }
        catch (IOException ignored) { }
    }

    public StoredMedia save(UUID entryId, int version, Path source) {
        try {
            if (source == null || !Files.isRegularFile(source) || Files.size(source) > MAX_AUDIO_BYTES)
                throw validation("Audio bắt buộc và không được vượt quá 20 MB.");
            return save(entryId, version, Files.readAllBytes(source));
        } catch (IOException failure) {
            throw new ApiFailure("AUDIO_STORAGE_FAILED", HttpStatus.INTERNAL_SERVER_ERROR, "Không thể đọc tệp audio.");
        }
    }

    public StoredMedia save(UUID entryId, int version, MultipartFile file) {
        if (file == null || file.isEmpty() || file.getSize() > MAX_AUDIO_BYTES)
            throw validation("Audio bắt buộc và không được vượt quá 20 MB.");
        try { return save(entryId, version, file.getBytes()); }
        catch (IOException error) { throw new ApiFailure("AUDIO_STORAGE_FAILED", HttpStatus.INTERNAL_SERVER_ERROR, "Không thể đọc tệp audio."); }
    }

    public StoredMedia save(UUID entryId, int version, byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_AUDIO_BYTES)
            throw validation("Audio bắt buộc và không được vượt quá 20 MB.");
        WavInfo info = inspectBytes(bytes);
        String fileName = UUID.randomUUID() + ".wav";
        if ("s3".equals(provider)) {
            String key = "admin-media/" + entryId + "/v" + version + "/" + fileName;
            try {
                s3.putObject(PutObjectRequest.builder().bucket(bucket).key(key).contentType("audio/wav")
                                .contentLength((long) bytes.length).build(), RequestBody.fromBytes(bytes));
                return new StoredMedia("@s3/" + key, info.durationSeconds(), info.sampleRateHz(), sha256(bytes), bytes.length);
            } catch (RuntimeException failure) {
                throw new ApiFailure("AUDIO_STORAGE_FAILED", HttpStatus.SERVICE_UNAVAILABLE,
                        "Không thể lưu audio vào kho dùng chung.");
            }
        }
        if (adminRoot == null) throw new ApiFailure("ADMIN_MEDIA_NOT_CONFIGURED", HttpStatus.SERVICE_UNAVAILABLE,
                "Kho audio quản trị chưa được cấu hình.");
        Path destination = adminRoot.resolve(entryId.toString()).resolve("v" + version).resolve(fileName).normalize();
        if (!destination.startsWith(adminRoot)) throw validation("Đường dẫn audio không hợp lệ.");
        try {
            Files.createDirectories(destination.getParent());
            Files.write(destination, bytes);
            return new StoredMedia("@admin/" + adminRoot.relativize(destination).toString().replace('\\', '/'),
                    info.durationSeconds(), info.sampleRateHz(), sha256(bytes), bytes.length);
        } catch (Exception failure) {
            try { Files.deleteIfExists(destination); } catch (IOException ignored) { }
            if (failure instanceof ApiFailure apiFailure) throw apiFailure;
            throw new ApiFailure("AUDIO_STORAGE_FAILED", HttpStatus.INTERNAL_SERVER_ERROR, "Không thể lưu tệp audio.");
        }
    }

    public boolean usesObjectStorage() { return "s3".equals(provider); }

    public String importDatasetAudio(Path source, String relativePath) {
        if (!usesObjectStorage()) return relativePath;
        try {
            byte[] bytes = Files.readAllBytes(source);
            String hash = sha256(bytes);
            String key = "dataset-media/" + hash + "/" + source.getFileName();
            try {
                s3.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build());
            } catch (S3Exception missing) {
                if (missing.statusCode() != 404) throw missing;
                s3.putObject(PutObjectRequest.builder().bucket(bucket).key(key).contentType("audio/wav")
                                .contentLength((long) bytes.length).build(), RequestBody.fromBytes(bytes));
            }
            return "@s3/" + key;
        } catch (IOException | RuntimeException failure) {
            throw new ApiFailure("AUDIO_STORAGE_FAILED", HttpStatus.SERVICE_UNAVAILABLE,
                    "Không thể đưa audio của bài học vào kho dùng chung.");
        }
    }

    /** Kept for local-only callers; object-backed media must use resource(), exists(), or inspect(String). */
    public Path resolve(String relativePath) {
        if (relativePath == null || relativePath.isBlank() || relativePath.startsWith("@s3/")) return null;
        boolean admin = relativePath.startsWith("@admin/");
        Path root = admin ? adminRoot : contentRoot;
        if (root == null) return null;
        String relative = admin ? relativePath.substring("@admin/".length()) : relativePath;
        Path candidate = root.resolve(relative).normalize();
        if (!candidate.startsWith(root) || !Files.isRegularFile(candidate)) return null;
        try {
            Path realRoot = root.toRealPath();
            Path realFile = candidate.toRealPath();
            return realFile.startsWith(realRoot) ? realFile : null;
        } catch (IOException invalid) { return null; }
    }

    public Resource resource(String relativePath) {
        if (relativePath == null || relativePath.isBlank()) return null;
        if (relativePath.startsWith("@s3/")) {
            if (s3 == null) return null;
            String key = relativePath.substring("@s3/".length());
            try {
                ResponseInputStream<GetObjectResponse> stream = s3.getObject(GetObjectRequest.builder().bucket(bucket).key(key).build());
                return new InputStreamResource(stream);
            } catch (RuntimeException missing) { return null; }
        }
        Path file = resolve(relativePath);
        return file == null ? null : new FileSystemResource(file);
    }

    public String cdnUrl(String relativePath) {
        if (cdnBaseUrl.isBlank() || relativePath == null || !relativePath.startsWith("@s3/")) return null;
        return cdnBaseUrl + "/" + relativePath.substring("@s3/".length());
    }

    public boolean exists(String relativePath) {
        if (relativePath == null || relativePath.isBlank()) return false;
        if (!relativePath.startsWith("@s3/")) return resolve(relativePath) != null;
        if (s3 == null) return false;
        try {
            s3.headObject(HeadObjectRequest.builder().bucket(bucket).key(relativePath.substring("@s3/".length())).build());
            return true;
        } catch (RuntimeException missing) { return false; }
    }

    public void delete(String relativePath) {
        if (relativePath == null || relativePath.isBlank()) return;
        if (relativePath.startsWith("@s3/")) {
            if (s3 != null) try {
                s3.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(relativePath.substring("@s3/".length())).build());
            } catch (RuntimeException ignored) { }
            return;
        }
        Path file = resolve(relativePath);
        if (file == null) return;
        try { Files.deleteIfExists(file); } catch (IOException ignored) { }
    }

    public WavInfo inspect(String relativePath) {
        if (relativePath != null && relativePath.startsWith("@s3/")) {
            if (s3 == null) throw unavailable();
            String key = relativePath.substring("@s3/".length());
            Path temporary = null;
            try {
                temporary = Files.createTempFile("english-app-audio-", ".wav");
                s3.getObject(GetObjectRequest.builder().bucket(bucket).key(key).build(), ResponseTransformer.toFile(temporary));
                return inspect(temporary);
            } catch (RuntimeException | IOException failure) {
                throw new ApiFailure("AUDIO_NOT_AVAILABLE", HttpStatus.NOT_FOUND, "Không tìm thấy tệp audio.");
            } finally {
                if (temporary != null) try { Files.deleteIfExists(temporary); } catch (IOException ignored) { }
            }
        }
        Path path = resolve(relativePath);
        if (path == null) throw new ApiFailure("AUDIO_NOT_AVAILABLE", HttpStatus.NOT_FOUND, "Không tìm thấy tệp audio.");
        return inspect(path);
    }

    public WavInfo inspect(Path path) {
        Double duration = LessonContentImporter.wavDurationSeconds(path);
        if (duration == null || duration <= 0) throw validation("Audio phải là tệp WAV giải mã được và có thời lượng lớn hơn 0.");
        try {
            var format = javax.sound.sampled.AudioSystem.getAudioFileFormat(path.toFile()).getFormat();
            return new WavInfo(duration, Math.max(0, Math.round(format.getSampleRate())));
        } catch (Exception error) { throw validation("Audio WAV không hợp lệ."); }
    }

    private WavInfo inspectBytes(byte[] bytes) {
        Path temporary = null;
        try {
            temporary = Files.createTempFile("english-app-audio-", ".wav");
            Files.write(temporary, bytes);
            return inspect(temporary);
        } catch (IOException failure) {
            throw new ApiFailure("AUDIO_STORAGE_FAILED", HttpStatus.INTERNAL_SERVER_ERROR, "Không thể kiểm tra tệp audio.");
        } finally {
            if (temporary != null) try { Files.deleteIfExists(temporary); } catch (IOException ignored) { }
        }
    }

    public record WavInfo(double durationSeconds, int sampleRateHz) { }

    private static Path root(String value) {
        return value == null || value.isBlank() ? null : Path.of(value).toAbsolutePath().normalize();
    }
    private static String sha256(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }
    private static ApiFailure validation(String message) { return new ApiFailure("VALIDATION_ERROR", HttpStatus.BAD_REQUEST, message); }
    private static ApiFailure unavailable() { return new ApiFailure("MEDIA_STORAGE_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
            "Kho audio dùng chung chưa được cấu hình."); }
}
