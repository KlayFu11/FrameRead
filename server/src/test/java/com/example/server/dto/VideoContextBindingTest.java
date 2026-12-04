package com.example.server.dto;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class VideoContextBindingTest {
    private static final String FINGERPRINT = "a".repeat(64);
    private static final List<VideoContext.VideoSegment> SEGMENTS = List.of(
            new VideoContext.VideoSegment(0, 1_000, "text", List.of(), List.of()));

    @Test
    void legacyThreeArgumentContextRemainsUnbound() {
        VideoContext context = new VideoContext("source", "goal", SEGMENTS);

        assertNull(context.binding());
        assertEquals("goal", context.userGoal());
    }

    @Test
    void goalAndSegmentViewsPreservePublishedMaterialBinding() {
        VideoContext.MaterialBinding binding = new VideoContext.MaterialBinding(
                FINGERPRINT, null, "SUBTITLE", "CUE");
        VideoContext context = new VideoContext("source", "", SEGMENTS, binding);

        assertSame(binding, context.withGoal("new goal").binding());
        assertSame(binding, context.withSegments(List.of(SEGMENTS.getFirst())).binding());
        assertEquals("media:fixed-materials", binding.checkpointKey());
        assertEquals("PLATFORM_SUBTITLE", binding.textSourceKind());
        assertEquals("new goal", context.withGoal("new goal").userGoal());
    }

    @Test
    void oldCheckpointPayloadWithoutBindingStillDeserializes() throws Exception {
        String payload = "{\"source\":\"source\",\"userGoal\":\"goal\",\"segments\":["
                + "{\"startMs\":0,\"endMs\":1000,\"transcript\":\"text\","
                + "\"ocrTexts\":[],\"evidenceFrames\":[]}]}";

        VideoContext context = new ObjectMapper().readValue(payload, VideoContext.class);

        assertNull(context.binding());
        assertEquals(1, context.segments().size());
    }

    @Test
    void bindingRejectsNonSha256Fingerprint() {
        assertThrows(IllegalArgumentException.class,
                () -> new VideoContext.MaterialBinding("private", "media:fixed-materials", "ASR", "FRAGMENT"));
    }
}
