package com.englishapp.server.content;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import com.englishapp.server.auth.ApiFailure;

@Component
public class HttpTtsProvider implements TtsProvider {
    private final String endpoint;
    private final String apiKey;
    private final ObjectMapper json;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public HttpTtsProvider(@Value("${app.tts.endpoint:}") String endpoint,
            @Value("${app.tts.api-key:}") String apiKey, ObjectMapper json) {
        this.endpoint = endpoint == null ? "" : endpoint.trim();
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.json = json;
    }

    @Override public boolean isConfigured() { return !endpoint.isBlank() && !apiKey.isBlank(); }

    @Override public byte[] synthesizeWav(String text, String voice) throws Exception {
        if (!isConfigured()) throw new ApiFailure("TTS_NOT_CONFIGURED", HttpStatus.SERVICE_UNAVAILABLE,
                "Nhà cung cấp TTS chưa được cấu hình.");
        String body = json.writeValueAsString(Map.of("text", text, "voice", voice, "format", "wav"));
        HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint)).timeout(Duration.ofSeconds(60))
                .header("Authorization", "Bearer " + apiKey).header("Content-Type", "application/json")
                .header("Accept", "audio/wav")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() < 200 || response.statusCode() >= 300)
            throw new IllegalStateException("TTS provider returned HTTP " + response.statusCode());
        if (response.body().length > 20 * 1024 * 1024)
            throw new ApiFailure("AUDIO_TOO_LARGE", HttpStatus.BAD_GATEWAY, "Audio TTS vượt quá 20 MB.");
        String contentType = response.headers().firstValue("Content-Type").orElse("").toLowerCase(java.util.Locale.ROOT);
        if (!contentType.contains("audio/wav") && !contentType.contains("audio/x-wav") && !contentType.contains("application/octet-stream"))
            throw new ApiFailure("TTS_INVALID_AUDIO", HttpStatus.BAD_GATEWAY, "Nhà cung cấp TTS không trả tệp WAV.");
        return response.body();
    }
}
