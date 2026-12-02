package com.englishapp.server.content;

import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.AudioFileFormat;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class LessonContentImporterTest {
    @TempDir Path tempDir;

    @Test void readsDurationFromWavMetadataWithoutLoadingTheWholeAudio() throws Exception {
        Path wav = tempDir.resolve("lesson.wav");
        AudioFormat format = new AudioFormat(8000, 16, 1, true, false);
        byte[] pcm = new byte[16000]; // 8,000 frames per second, one second total.
        try (AudioInputStream input = new AudioInputStream(new ByteArrayInputStream(pcm), format, 8000)) {
            assertTrue(AudioSystem.write(input, AudioFileFormat.Type.WAVE, wav.toFile()) > 0);
        }

        assertEquals(1.0, LessonContentImporter.wavDurationSeconds(wav), 0.001);
    }

    @Test void missingOrUnsupportedWavDurationDoesNotInventMetadata() throws Exception {
        Path invalid = tempDir.resolve("not-a-wave.wav");
        java.nio.file.Files.writeString(invalid, "not audio");
        assertNull(LessonContentImporter.wavDurationSeconds(invalid));
    }

    @Test void fillsTheListeningAssetReferencedByIdEvenWhenItsFilenameDiffers() throws Exception {
        Path wav = tempDir.resolve("actual-listening-file.wav");
        AudioFormat format = new AudioFormat(8000, 16, 1, true, false);
        try (AudioInputStream input = new AudioInputStream(new ByteArrayInputStream(new byte[16000]), format, 8000)) {
            AudioSystem.write(input, AudioFileFormat.Type.WAVE, wav.toFile());
        }
        JsonNode lesson = new ObjectMapper().readTree("{\"listening\":{\"audio_asset_id\":\"listen-1\"},"
                + "\"audio_assets\":[{\"asset_id\":\"listen-1\",\"file_name\":\"stale-name.wav\",\"duration_seconds\":null},"
                + "{\"asset_id\":\"pronunciation-1\",\"duration_seconds\":null}]}" );

        LessonContentImporter.applyListeningAudioDuration(lesson, wav);

        assertEquals(1.0, lesson.path("audio_assets").get(0).path("duration_seconds").asDouble(), 0.001);
        assertTrue(lesson.path("audio_assets").get(1).path("duration_seconds").isNull());
    }
}
