package com.example.server.utils;

import io.minio.MinioClient;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class MinioEvidenceReferenceTest {
    @Test
    void frameCleanupNeverTreatsSourceTimestampFallbackAsAnOwnedFrame() {
        MinioUtils minio = new MinioUtils(mock(MinioClient.class), mock(MinioClient.class), "videos", "http://localhost:9000");
        assertTrue(minio.isEvidenceFrame("http://localhost:9000/videos/evidence-frames/legacy.jpg"));
        assertTrue(minio.isEvidenceFrame("http://localhost:9000/videos/media/7/evidence-frames/new.jpg"));
        assertFalse(minio.isEvidenceFrame("http://localhost:9000/videos/source.mp4#timestampMs=1000"));
        assertFalse(minio.isEvidenceFrame("http://localhost:9000/videos/media/7/source.mp4"));
        assertFalse(minio.isEvidenceFrame("http://external/videos/evidence-frames/other.jpg"));
    }
}
