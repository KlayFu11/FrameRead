package com.example.server.service;

import com.example.server.dto.TranscriptSegment;
import com.example.server.entity.MediaFile;
import com.example.server.service.source.*;
import com.example.server.utils.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class VideoContextMaterialsTest {
    @TempDir Path directory;
    private final ThreadPoolTaskExecutor textExecutor = new ThreadPoolTaskExecutor();
    private final ThreadPoolTaskExecutor frameExecutor = new ThreadPoolTaskExecutor();
    private final SourceSubtitleService source = mock(SourceSubtitleService.class);
    private final SegmentedTranscriptionService asr = mock(SegmentedTranscriptionService.class);
    private final MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
    private final MinioUtils minio = mock(MinioUtils.class);
    private final OcrUtils ocr = mock(OcrUtils.class);
    private VideoContextService service;

    @BeforeEach
    void setup() throws Exception {
        textExecutor.initialize();
        frameExecutor.initialize();
        MediaFile media = new MediaFile();
        media.setSourceIdentity(new ObjectMapper().writeValueAsString(new SourceIdentity("YOUTUBE", "https://www.youtube.com/watch?v=ABCDEFGHIJK",
                "YOUTUBE", "ABCDEFGHIJK", null, null, null, null, null, false)));
        when(lifecycle.requireActive(7L)).thenReturn(media);
        when(minio.readableSource(anyString())).thenAnswer(call -> call.getArgument(0));
        when(minio.objectUrl(anyString())).thenAnswer(call -> "http://minio/" + call.getArgument(0));
        when(lifecycle.reserveCandidate(anyLong(), anyString(), any(), any())).thenReturn("resource");
        when(asr.transcribe(anyString(), any(), any(), any(Runnable.class))).thenReturn(List.of(new TranscriptSegment(1250, 2375, "  ASR raw text  ")));
        service = spy(new VideoContextService(asr, ocr, minio, textExecutor, frameExecutor, mock(AgentTelemetry.class),
                lifecycle, new SubtitleSelectionService(source, new ObjectMapper()), new ObjectMapper()));
        doNothing().when(service).runCommand(anyList(), anyList());
    }

    @AfterEach
    void shutdown() { textExecutor.shutdown(); frameExecutor.shutdown(); }

    @Test
    void validPlatformSubtitleSuppressesAsrAndPreservesRawCueMapping() throws Exception {
        var track = new SubtitleCandidate("manual", "zh-CN", "manual", "json", URI.create("https://example.com/subtitle"));
        when(source.list(any(), any(), any())).thenReturn(List.of(track));
        byte[] original = "{\"body\":[{\"from\":1.25,\"to\":2.375,\"content\":\" 原文  测试 \"}]}".getBytes(StandardCharsets.UTF_8);
        when(source.fetch(eq(track), any())).thenReturn(new SubtitleOriginal(original, "json"));
        var material = service.prepare(7L, "source", "trace", "attempt");
        assertEquals("SUBTITLE", material.text().kind());
        assertArrayEquals(original, material.text().original());
        assertEquals(" 原文  测试 ", material.text().observations().getFirst().rawText());
        assertEquals("原文 测试", material.context().transcriptText());
        assertEquals(2375, material.context().segments().getFirst().endMs());
        assertEquals("", material.context().userGoal());
        verify(asr, never()).transcribe(anyString(), any(), any(), any(Runnable.class));
    }

    @Test
    void emptySubtitlesFallBackToAsrWithoutChangingFragmentPrecision() {
        when(source.list(any(), any(), any())).thenReturn(List.of());
        var material = service.prepare(7L, "source", "trace", "attempt");
        assertEquals("ASR", material.text().kind());
        assertEquals("FRAGMENT", material.text().observations().getFirst().precision());
        assertEquals("  ASR raw text  ", material.text().observations().getFirst().rawText());
        assertEquals(2375, material.text().observations().getFirst().endMs());
        assertEquals("ASR raw text", material.context().transcriptText());
    }

    @Test
    void bothBranchesEmptyCannotProduceFixedMaterials() throws Exception {
        when(source.list(any(), any(), any())).thenReturn(List.of());
        when(asr.transcribe(anyString(), any(), any(), any(Runnable.class))).thenReturn(List.of(new TranscriptSegment(0, 1375, " ")));
        assertThrows(IllegalStateException.class, () -> service.prepare(7L, "source", "trace", "attempt"));
        verify(minio, never()).removeFile(anyString());
    }

    @Test
    void unavailableFrameExecutorStillAllowsValidTextBranch() {
        frameExecutor.shutdown();
        var material = service.prepare(7L, "source", "trace", "attempt");
        assertEquals("ASR raw text", material.context().transcriptText());
        assertTrue(material.frames().isEmpty());
    }

    @Test
    void deletionAtFinalValidationIsFatalEvenAfterSuccessfulTranscription() {
        when(source.list(any(), any(), any())).thenReturn(List.of());
        MediaFile media = new MediaFile();
        when(lifecycle.requireActive(7L)).thenReturn(media).thenThrow(new java.util.NoSuchElementException("deleted"));
        assertThrows(IllegalStateException.class, () -> service.prepare(7L, "source", "trace", "attempt"));
        verify(minio, never()).removeFile(anyString());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "S4_FFMPEG_INTEGRATION", matches = "true")
    void realFfmpegProducesMeasuredTailAndFrameContentFingerprint() throws Exception {
        Path video = directory.resolve("sample.mkv");
        Process fixture = new ProcessBuilder("ffmpeg", "-y", "-f", "lavfi", "-i", "testsrc2=size=160x90:rate=10",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=16000", "-t", "2.375", "-c:v", "ffv1", "-c:a", "pcm_s16le", video.toString())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertTrue(fixture.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, fixture.exitValue());
        when(lifecycle.requireActive(7L)).thenReturn(new MediaFile());
        var provider = mock(AliyunAsrUtils.class);
        when(provider.audioToText(anyString())).thenReturn(" actual audio ");
        when(ocr.recognize(any())).thenReturn("actual OCR");
        AtomicReference<String> uploadedHash = new AtomicReference<>();
        doAnswer(call -> {
            java.io.File frame = call.getArgument(0);
            uploadedHash.set(FixedMaterialFingerprint.sha256(Files.readAllBytes(frame.toPath())));
            return null;
        }).when(minio).uploadLocalObject(any(), anyString());
        var real = new VideoContextService(new SegmentedTranscriptionService(provider, mock(AgentTelemetry.class)), ocr, minio,
                textExecutor, frameExecutor, mock(AgentTelemetry.class), lifecycle,
                new SubtitleSelectionService(source, new ObjectMapper()), new ObjectMapper());
        var material = real.prepare(7L, video.toString(), "trace", "attempt-real");
        assertEquals(2375, material.text().observations().getFirst().endMs());
        assertEquals(" actual audio ", material.text().observations().getFirst().rawText());
        assertEquals(0, material.frames().getFirst().timestampMs());
        assertEquals(uploadedHash.get(), material.frames().getLast().sha256());
        assertEquals("", material.context().userGoal());
    }
}
