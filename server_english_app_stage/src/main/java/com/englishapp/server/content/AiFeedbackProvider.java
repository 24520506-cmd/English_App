package com.englishapp.server.content;

import tools.jackson.databind.JsonNode;

public interface AiFeedbackProvider {
    boolean isConfigured();
    JsonNode review(JsonNode input) throws Exception;
}
