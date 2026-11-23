package com.example.server.service;

import com.example.server.service.source.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SubtitleSelectionServiceTest {
    private static final SourceIdentity IDENTITY = new SourceIdentity("YOUTUBE", "https://youtube.com/watch?v=video", "YOUTUBE", "video", null, null, null, null, null, false);
    @Test
    void skipsInvalidManualChineseThenAdoptsManualEnglishBeforeAutomaticChinese() {
        var source = mock(SourceSubtitleService.class);
        var identity = new SourceIdentity("YOUTUBE", "https://youtube.com/watch?v=video", "YOUTUBE", "video", null, null, null, null, null, false);
        var bad = candidate("a", "zh-CN", "manual", "vtt");
        var good = candidate("b", "en", "manual", "vtt");
        var automatic = candidate("c", "zh", "auto", "vtt");
        when(source.list(eq(identity), any(Path.class), any(Instant.class))).thenReturn(List.of(automatic, good, bad));
        when(source.fetch(eq(bad), any())).thenReturn(original("WEBVTT\n\n00:02.000 --> 00:01.000\nbad\n", "vtt"));
        when(source.fetch(eq(good), any())).thenReturn(original("WEBVTT\n\n00:01.250 --> 00:02.500\n  Hello world  \n", "vtt"));
        var result = new SubtitleSelectionService(source, new ObjectMapper()).select(identity, Path.of("."));
        assertEquals("SUBTITLE", result.kind());
        assertEquals("en", result.language());
        assertEquals(1250, result.observations().getFirst().startMs());
        assertEquals(2500, result.observations().getFirst().endMs());
        assertEquals("  Hello world  ", result.observations().getFirst().rawText());
        assertEquals("Hello world", result.observations().getFirst().normalizedText());
        assertEquals("REJECTED", result.attempts().getFirst().outcome());
        verify(source, never()).fetch(eq(automatic), any());
    }

    @Test
    void supportsBilibiliJsonYoutubeJson3AndSrtWithActualTimes() {
        String[] bodies = {"{\"body\":[{\"from\":1.25,\"to\":2.5,\"content\":\" 中文 \"}]}",
                "{\"events\":[{\"tStartMs\":0,\"wWinId\":1},{\"tStartMs\":1250,\"dDurationMs\":1250,\"segs\":[{\"utf8\":\" 中\"},{\"utf8\":\"文 \"}]}]}",
                "1\r\n00:00:01,250 --> 00:00:02,500\r\n 中文 \r\n"};
        String[] formats = {"json", "json3", "srt"};
        for (int i = 0; i < formats.length; i++) {
            var result = selectSingle(bodies[i], formats[i]);
            assertEquals("SUBTITLE", result.kind(), formats[i]);
            assertEquals(1250, result.observations().getFirst().startMs());
            assertEquals(2500, result.observations().getFirst().endMs());
            assertEquals(" 中文 ", result.observations().getFirst().rawText());
            assertEquals("中文", result.observations().getFirst().normalizedText());
            assertArrayEquals(bodies[i].getBytes(StandardCharsets.UTF_8), result.original());
        }
    }

    @Test
    void invalidTailRejectsWholeTrackAndEmptyCuesNeverCountAsAdoption() {
        var invalidTail = selectSingle("WEBVTT\n\n00:01.000 --> 00:02.000\nvalid\n\n00:05.000 --> 00:04.000\ninvalid\n", "vtt");
        assertEquals("NONE", invalidTail.kind());
        assertEquals("INVALID_SUBTITLE", invalidTail.attempts().getFirst().reason());
        assertEquals("NONE", selectSingle("WEBVTT\n\n00:01.000 --> 00:02.000\n<b> </b>\n", "vtt").kind());
        assertEquals("NONE", selectSingle("{\"body\":[{\"from\":-1,\"to\":2,\"content\":\"bad\"}]}", "json").kind());
        assertEquals("NONE", selectSingle("{\"events\":[{\"tStartMs\":0,\"segs\":[{\"utf8\":\"missing duration\"}]}]}", "json3").kind());
        assertEquals("NONE", selectSingle("WEBVTT\n", "vtt").kind());
        assertEquals("NONE", selectSingle("{\"body\":[{\"from\":1,\"to\":2,\"content\":\"valid\"}]} trailing garbage", "json").kind());
    }

    @Test
    void rejectsOversizedTrackInsteadOfAdoptingAValidPrefix() {
        String body = "WEBVTT\n\n00:01.000 --> 00:02.000\n" + "a".repeat(16 * 1024 * 1024);
        var result = selectSingle(body, "vtt");
        assertEquals("NONE", result.kind());
        assertEquals("REJECTED", result.attempts().getFirst().outcome());
    }

    @Test
    void rejectsCuesWithDecreasingStartTimesWithoutSortingTheOriginalTrack() {
        var result = selectSingle("WEBVTT\n\n00:03.000 --> 00:04.000\nlate\n\n"
                + "00:02.000 --> 00:03.000\nearly\n", "vtt");

        assertEquals("NONE", result.kind());
        assertEquals("INVALID_SUBTITLE", result.attempts().getFirst().reason());
    }

    @Test
    void coordinationLossAfterFirstTrackFailureDoesNotFetchSecondTrack() {
        var source = mock(SourceSubtitleService.class);
        var first = candidate("first", "zh", "manual", "vtt");
        var second = candidate("second", "zh", "manual", "vtt");
        when(source.list(eq(IDENTITY), any(Path.class), any())).thenReturn(List.of(first, second));
        when(source.fetch(eq(first), any())).thenThrow(new IllegalStateException("source failed"));
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        Runnable guard = () -> {
            if (checks.incrementAndGet() == 3) throw new FixedMaterialStore.MaterialCoordinationException("LEASE_LOST");
        };

        var error = assertThrows(FixedMaterialStore.MaterialCoordinationException.class,
                () -> new SubtitleSelectionService(source, new ObjectMapper()).select(IDENTITY, Path.of("."), guard));

        assertEquals("LEASE_LOST", error.getMessage());
        verify(source, never()).fetch(eq(second), any());
    }

    @Test
    void equalPriorityUsesStableTrackIdAndMalformedUtf8IsRejected() {
        var source = mock(SourceSubtitleService.class);
        var first = candidate("a", "zh", "manual", "vtt");
        var second = candidate("b", "zh", "manual", "vtt");
        when(source.list(eq(IDENTITY), any(Path.class), any())).thenReturn(List.of(second, first));
        when(source.fetch(eq(first), any())).thenReturn(new SubtitleOriginal(new byte[]{(byte) 0xC3, (byte) 0x28}, "vtt"));
        when(source.fetch(eq(second), any())).thenReturn(original("WEBVTT\n\n00:01.000 --> 00:02.000\nvalid\n", "vtt"));
        var result = new SubtitleSelectionService(source, new ObjectMapper()).select(IDENTITY, Path.of("."));
        assertEquals("a", result.attempts().getFirst().trackId());
        assertEquals("REJECTED", result.attempts().getFirst().outcome());
        assertEquals("b", result.attempts().getLast().trackId());
        assertEquals("ADOPTED", result.attempts().getLast().outcome());
    }

    @Test
    void totalDeadlineIncludesEnumerationAndCapsTrackDeadline() {
        var source = mock(SourceSubtitleService.class);
        var track = candidate("first", "zh", "manual", "vtt");
        when(source.list(eq(IDENTITY), any(Path.class), any())).thenReturn(List.of(track));
        var service = new SubtitleSelectionService(source, new ObjectMapper());
        org.springframework.test.util.ReflectionTestUtils.setField(service, "totalSeconds", 1L);
        Instant start = Instant.now();
        when(source.fetch(eq(track), any())).thenAnswer(call -> {
            Instant deadline = call.getArgument(1);
            assertFalse(deadline.isAfter(start.plusSeconds(2)));
            Thread.sleep(1100);
            return original("WEBVTT\n\n00:01.000 --> 00:02.000\nlate\n", "vtt");
        });
        assertEquals("NONE", service.select(IDENTITY, Path.of(".")).kind());
    }

    private static com.example.server.dto.FixedMediaMaterials.TextMaterial selectSingle(String text, String format) {
        var source = mock(SourceSubtitleService.class);
        var candidate = candidate("track", "zh", "manual", format);
        when(source.list(eq(IDENTITY), any(Path.class), any())).thenReturn(List.of(candidate));
        when(source.fetch(eq(candidate), any())).thenReturn(original(text, format));
        return new SubtitleSelectionService(source, new ObjectMapper()).select(IDENTITY, Path.of("."));
    }

    private static SubtitleCandidate candidate(String id, String language, String type, String format) {
        return new SubtitleCandidate(id, language, type, format, URI.create("https://example.com/" + id));
    }
    private static SubtitleOriginal original(String text, String format) {
        return new SubtitleOriginal(text.getBytes(StandardCharsets.UTF_8), format);
    }
}
