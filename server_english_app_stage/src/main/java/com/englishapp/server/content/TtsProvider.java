package com.englishapp.server.content;

public interface TtsProvider {
    boolean isConfigured();
    byte[] synthesizeWav(String text, String voice) throws Exception;
}
