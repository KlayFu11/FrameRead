package com.example.server.service.source;

import com.example.server.config.SourceProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "SOURCE_SUBTITLE_FIXTURE_IMAGE", matches = ".+")
class SourceSubtitleRuntimeTest {
    @TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.ON_SUCCESS) Path directory;

    @Test
    void controlledContainerActionEnumeratesTracksWithoutDownloadingVideo() throws Exception {
        var properties = new SourceProperties();
        properties.setRuntimeImage(System.getenv("SOURCE_SUBTITLE_FIXTURE_IMAGE"));
        var executor = new BoundedSourceExecutor(properties);
        var service = new SourceSubtitleService(properties, executor, null);
        var identity = new SourceIdentity("YOUTUBE", "https://www.youtube.com/watch?v=abcdefghijk",
                "YOUTUBE", "abcdefghijk", null, "abcdefghijk", null, null, null, false);
        Path requestDirectory = directory.resolve("not-created");
        assertFalse(Files.exists(requestDirectory));
        var candidates = service.list(identity, requestDirectory, Instant.now().plusSeconds(45));
        assertEquals(1, candidates.size());
        assertEquals("MANUAL", candidates.getFirst().type());
        assertEquals("vtt", candidates.getFirst().format());
        assertTrue(executor.executionSettled(requestDirectory));
        assertFalse(Files.exists(requestDirectory.resolve("executor-container")));
        try (var files = Files.list(requestDirectory)) {
            assertTrue(files.noneMatch(path -> path.getFileName().toString().startsWith("video.")));
        }
        assertTrue(Files.readString(requestDirectory.resolve("source-request.json")).contains("inspect-subtitles"));
    }
}
