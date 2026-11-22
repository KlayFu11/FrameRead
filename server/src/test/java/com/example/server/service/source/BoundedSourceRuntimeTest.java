package com.example.server.service.source;

import com.example.server.config.SourceProperties;
import com.example.server.exception.SourceException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "SOURCE_RUNTIME_TEST_IMAGE", matches = ".+")
class BoundedSourceRuntimeTest {
    @TempDir Path directory;

    @Test
    void blockedToolNetworkIsBoundedAndTheEntireContainerIsStopped() {
        SourceProperties properties = new SourceProperties();
        properties.setRuntimeImage(System.getenv("SOURCE_RUNTIME_TEST_IMAGE"));
        BoundedSourceExecutor executor = new BoundedSourceExecutor(properties);
        long started = System.nanoTime();
        SourceException failure = assertThrows(SourceException.class, () -> executor.inspect(
                "http://169.254.169.254/latest/meta-data/", directory, Instant.now().plusSeconds(30)));
        assertEquals("SOURCE_TIMEOUT", failure.reason());
        assertEquals("RESOLUTION", failure.stage());
        assertTrue(executor.executionSettled(directory));
        assertFalse(Files.exists(directory.resolve("video.mp4")));
        long elapsed = (System.nanoTime() - started) / 1_000_000;
        assertTrue(elapsed < 50_000, "source timeout and cleanup elapsed " + elapsed + "ms");
    }
}
