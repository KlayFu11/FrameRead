package com.example.server.service;

import com.example.server.utils.AliyunAsrUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import javax.sound.sampled.*;
import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class SegmentedTranscriptionServiceTest {
    @TempDir Path directory;

    @Test
    void preservesRawFragmentsAndMeasuresShortTailInsteadOfInventingSixtySeconds() throws Exception {
        var asr = mock(AliyunAsrUtils.class);
        when(asr.audioToText(anyString())).thenReturn("  first fragment  ", "tail");
        var service = spy(new SegmentedTranscriptionService(asr, mock(AgentTelemetry.class)));
        doAnswer(call -> {
            Path pattern = call.getArgument(1);
            wav(Path.of(pattern.toString().replace("%03d", "000")), 60_000);
            wav(Path.of(pattern.toString().replace("%03d", "001")), 1_375);
            return null;
        }).when(service).runFfmpeg(anyString(), any());
        var result = service.transcribe("video", directory, "trace");
        assertEquals(2, result.size());
        assertEquals("  first fragment  ", result.getFirst().text());
        assertEquals(60_000, result.getLast().startMs());
        assertEquals(61_375, result.getLast().endMs());
        assertEquals("FRAGMENT", result.getLast().precision());
    }

    @Test
    void failedAndEmptyFragmentsRemainVisibleWithTheirActualRanges() throws Exception {
        var asr = mock(AliyunAsrUtils.class);
        when(asr.audioToText(anyString())).thenThrow(new IllegalStateException("provider unavailable")).thenReturn("  ", "valid");
        var service = spy(new SegmentedTranscriptionService(asr, mock(AgentTelemetry.class)));
        doAnswer(call -> {
            Path pattern = call.getArgument(1);
            for (int i = 0; i < 3; i++) wav(Path.of(pattern.toString().replace("%03d", String.format("%03d", i))), 1250);
            return null;
        }).when(service).runFfmpeg(anyString(), any());
        var result = service.transcribe("video", directory, "trace");
        assertEquals(java.util.List.of("FAILED", "EMPTY", "VALID"), result.stream().map(s -> s.status()).toList());
        assertEquals(2500, result.getLast().startMs());
        assertEquals(3750, result.getLast().endMs());
    }

    private static void wav(Path file, int milliseconds) throws Exception {
        var format = new AudioFormat(16_000, 16, 1, true, false);
        int frames = milliseconds * 16;
        try (var audio = new AudioInputStream(new ByteArrayInputStream(new byte[frames * 2]), format, frames)) {
            AudioSystem.write(audio, AudioFileFormat.Type.WAVE, file.toFile());
        }
    }

    @Test
    void authorizationLostAfterAnInflightFragmentPreventsTheNextProviderCall() throws Exception {
        var lost = new java.util.concurrent.atomic.AtomicBoolean();
        var asr = mock(AliyunAsrUtils.class);
        when(asr.audioToText(anyString())).thenAnswer(call -> { lost.set(true); return "first result"; });
        var service = spy(new SegmentedTranscriptionService(asr, mock(AgentTelemetry.class)));
        doAnswer(call -> {
            Path pattern = call.getArgument(1);
            wav(Path.of(pattern.toString().replace("%03d", "000")), 1250);
            wav(Path.of(pattern.toString().replace("%03d", "001")), 1250);
            return null;
        }).when(service).runFfmpeg(anyString(), any());
        assertThrows(FixedMaterialStore.MaterialCoordinationException.class,
                () -> service.transcribe("video", directory, "trace", () -> {
                    if (lost.get()) throw new FixedMaterialStore.MaterialCoordinationException("EXECUTION_LOST");
                }));
        verify(asr, times(1)).audioToText(anyString());
    }
}
