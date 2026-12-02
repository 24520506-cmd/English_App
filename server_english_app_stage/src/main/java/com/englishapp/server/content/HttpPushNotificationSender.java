package com.englishapp.server.content;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
public class HttpPushNotificationSender implements PushNotificationSender {
    private final String endpoint;
    private final String apiKey;
    private final ObjectMapper json;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public HttpPushNotificationSender(@Value("${app.push.endpoint:}") String endpoint,
            @Value("${app.push.api-key:}") String apiKey, ObjectMapper json) {
        this.endpoint = endpoint == null ? "" : endpoint.trim();
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.json = json;
    }
    @Override public boolean isConfigured() { return !endpoint.isBlank() && !apiKey.isBlank(); }

    @Override public void send(String pushToken, UUID userId, List<UUID> milestoneIds, int reminderWindow) throws Exception {
        if (!isConfigured()) return;
        String body = json.writeValueAsString(Map.of("token", pushToken, "user_id", userId.toString(),
                "milestone_ids", milestoneIds.stream().map(UUID::toString).toList(),
                "count", milestoneIds.size(), "reminder_window", reminderWindow,
                "title", "Thời gian ôn tập", "body", reminderWindow == 21
                        ? "Các mốc ôn tập hôm nay sắp hết hạn." : "Bạn có mốc ôn tập đến hạn hôm nay."));
        HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint)).timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer " + apiKey).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
        if (response.statusCode() < 200 || response.statusCode() >= 300)
            throw new IllegalStateException("Push gateway returned HTTP " + response.statusCode());
    }
}
