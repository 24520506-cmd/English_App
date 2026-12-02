package com.englishapp.server.content;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;
import com.englishapp.server.auth.ApiFailure;

@Component
public class ContentMediaStorage {
    private static final long MAX_AUDIO_BYTES = 20L * 1024 * 1024;
    private final Path contentRoot;
    private final Path adminRoot;

    public ContentMediaStorage(@Value("${app.content.data-dir:}") String contentDir,
            @Value("${app.content.admin-media-dir:}") String adminDir) {
        this.contentRoot = root(contentDir);
        this.adminRoot = root(adminDir);
    }

    public record StoredMedia(String relativePath, double durationSeconds, int sampleRateHz, String sha256, long sizeBytes) { }

    public StoredMedia save(UUID entryId, int version, MultipartFile file) {
        if (file == null || file.isEmpty() || file.getSize() > MAX_AUDIO_BYTES)
            throw validation("Audio bắt buộc và không được vượt quá 20 MB.");
        try { return save(entryId, version, file.getBytes()); }
        catch (IOException error) { throw new ApiFailure("AUDIO_STORAGE_FAILED", HttpStatus.INTERNAL_SERVER_ERROR, "Không thể đọc tệp audio."); }
    }

    public StoredMedia save(UUID entryId, int version, byte[] bytes) {
        if (adminRoot == null) throw new ApiFailure("ADMIN_MEDIA_NOT_CONFIGURED", HttpStatus.SERVICE_UNAVAILABLE,
                "Kho audio quản trị chưa được cấu hình.");
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_AUDIO_BYTES)
            throw validation("Audio bắt buộc và không được vượt quá 20 MB.");
        Path destination = adminRoot.resolve(entryId.toString()).resolve("v" + version)
                .resolve(UUID.randomUUID() + ".wav").normalize();
        if (!destination.startsWith(adminRoot)) throw validation("Đường dẫn audio không hợp lệ.");
        try {
            Files.createDirectories(destination.getParent());
            Files.write(destination, bytes);
            WavInfo info = inspect(destination);
            return new StoredMedia("@admin/" + adminRoot.relativize(destination).toString().replace('\\', '/'),
                    info.durationSeconds(), info.sampleRateHz(), sha256(bytes), bytes.length);
        } catch (Exception invalid) {
            try { Files.deleteIfExists(destination); } catch (IOException ignored) { }
            if (invalid instanceof ApiFailure failure) throw failure;
            throw validation("Audio phải là tệp WAV giải mã được và có thời lượng lớn hơn 0.");
        }
    }

    public Path resolve(String relativePath) {
        if (relativePath == null || relativePath.isBlank()) return null;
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

    public WavInfo inspect(Path path) {
        Double duration = LessonContentImporter.wavDurationSeconds(path);
        if (duration == null || duration <= 0) throw validation("Audio phải là tệp WAV giải mã được và có thời lượng lớn hơn 0.");
        try {
            var format = javax.sound.sampled.AudioSystem.getAudioFileFormat(path.toFile()).getFormat();
            return new WavInfo(duration, Math.max(0, Math.round(format.getSampleRate())));
        } catch (Exception error) { throw validation("Audio WAV không hợp lệ."); }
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
}
