package com.englishapp.server.content;

import java.util.List;
import java.util.UUID;

public interface PushNotificationSender {
    boolean isConfigured();
    void send(String pushToken, UUID userId, List<UUID> milestoneIds, int reminderWindow) throws Exception;
}
