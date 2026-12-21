package com.example.server.service;

import com.example.server.dto.FixedMediaMaterials;
import com.example.server.dto.TranscriptSegment;
import com.example.server.dto.VideoContext;
import com.example.server.entity.MediaFile;
import com.example.server.utils.MinioUtils;
import com.example.server.utils.OcrUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class VideoContextReuseTest {
    static final String SHA = "a".repeat(64);
    static final FixedMediaMaterials.TextProcessing ASR =
            new FixedMediaMaterials.TextProcessing("ALIYUN", "paraformer", "cfg", "asr-segment-60s-v1", "COMPLETE");

    final SegmentedTranscriptionService transcription = mock(SegmentedTranscriptionService.class);
    final OcrUtils ocr = mock(OcrUtils.class);
    final MinioUtils minio = mock(MinioUtils.class);
    final MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
    final SubtitleSelectionService subtitles = mock(SubtitleSelectionService.class);
    final FixedMaterialReuseService reuse = mock(FixedMaterialReuseService.class);
    final FixedMaterialStore materials = mock(FixedMaterialStore.class);
    final ThreadPoolTaskExecutor asrExecutor = executor();
    final ThreadPoolTaskExecutor ocrExecutor = executor();
    final MediaFile media = new MediaFile();
    VideoContextService service;

    @BeforeEach
    void setup() {
        media.setId(7L); media.setUserId(1L); media.setSourceSha256(SHA); media.setSourceType("YOUTUBE");
        when(lifecycle.requireActive(7L)).thenReturn(media);
        when(minio.readableSource(anyString())).thenAnswer(call -> call.getArgument(0));
        when(minio.objectUrl(anyString())).thenAnswer(call -> "http://objects/bucket/" + call.getArgument(0));
        when(lifecycle.reserveCandidate(anyLong(), anyString(), any(), any())).thenReturn("token");
        service = spy(new VideoContextService(transcription, ocr, minio, asrExecutor, ocrExecutor,
                mock(AgentTelemetry.class), lifecycle, subtitles, new ObjectMapper(), reuse, materials));
    }

    @AfterEach
    void shutdown() {
        asrExecutor.shutdown();
        ocrExecutor.shutdown();
    }

    static ThreadPoolTaskExecutor executor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(8);
        executor.initialize();
        return executor;
    }

    static FixedMediaMaterials.TextMaterial subtitle() {
        return new FixedMediaMaterials.TextMaterial("SUBTITLE", "zh-CN", "manual", "CUE", "json",
                "{\"body\":[]}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                List.of(new FixedMediaMaterials.TextObservation(0, 1000, "原文", "原文", "CUE", "VALID")),
                List.of(), null);
    }

    static FixedMediaMaterials source(FixedMediaMaterials.TextMaterial text) {
        var frame = new FixedMediaMaterials.FrameMaterial(0, "b".repeat(64), "", "EMPTY",
                "http://objects/bucket/media/20/evidence-frames/a.jpg", "AVAILABLE");
        return new FixedMediaMaterials("s4-v2", "f".repeat(64), "text-v1", "context-v1", text, List.of(frame),
                FixedMaterialContext.compose("source", text, List.of(frame)),
                new FixedMediaMaterials.InputIdentity(SHA, "YOUTUBE", "video", 1, "member"));
    }

    FixedMaterialStore.BuildClaim claim() {
        return new FixedMaterialStore.BuildClaim(7L, "attempt",
                new FixedMaterialStore.Execution(7L, "scope", "admission", "execution", Long.MAX_VALUE));
    }

    @Test
    void wholeMaterialHitCopiesFramesWithoutLocalExtractionOrOcr() throws Exception {
        var text = subtitle();
        var source = source(text);
        when(subtitles.select(any(), any(), any())).thenReturn(text);
        when(reuse.plan(media)).thenReturn(new FixedMaterialReuseService.ReusePlan(SHA, List.of(source), ASR));
        when(reuse.wholeCandidate(any(), eq(text))).thenReturn(source);
        var copied = new FixedMediaMaterials.FrameMaterial(0, "b".repeat(64), "", "EMPTY",
                "http://objects/bucket/media/7/evidence-frames/new.jpg", "AVAILABLE");
        when(materials.copyFrames(any(), eq(source))).thenReturn(List.of(copied));

        var material = service.prepare(7L, "source", "trace", "attempt", () -> { }, claim());

        assertEquals(List.of(copied), material.frames());
        assertEquals("SUBTITLE", material.text().kind());
        verify(materials).copyFrames(any(), eq(source));
        verify(ocr, never()).recognize(any());
        verify(transcription, never()).transcribe(anyString(), any(), any(), any(Runnable.class));
        verify(service, never()).runCommand(anyList(), anyList());
    }

    @Test
    void mismatchRunsLocalProcessingAndKeepsThisRunSubtitle() throws Exception {
        var text = subtitle();
        when(subtitles.select(any(), any(), any())).thenReturn(text);
        when(reuse.plan(media)).thenReturn(new FixedMaterialReuseService.ReusePlan(SHA,
                List.of(source(text)), ASR));
        when(reuse.wholeCandidate(any(), eq(text))).thenReturn(null);

        var material = service.prepare(7L, "source", "trace", "attempt", () -> { }, claim());

        assertEquals("SUBTITLE", material.text().kind());
        assertEquals(List.of(), material.frames());
        verify(materials, never()).copyFrames(any(), any());
        verify(service).runCommand(anyList(), anyList());
    }

    @Test
    void slowCandidateVerificationDoesNotBlockLocalFrames() throws Exception {
        var text = subtitle();
        var source = source(text);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "reuseSourceWaitMs", 50L);
        when(subtitles.select(any(), any(), any())).thenReturn(text);
        when(reuse.plan(media)).thenAnswer(call -> {
            Thread.sleep(300);
            return new FixedMaterialReuseService.ReusePlan(SHA, List.of(source), ASR);
        });
        when(reuse.wholeCandidate(any(), eq(text))).thenReturn(source);

        var material = service.prepare(7L, "source", "trace", "attempt", () -> { }, claim());

        assertEquals("SUBTITLE", material.text().kind());
        verify(materials, never()).copyFrames(any(), any());
        verify(service).runCommand(anyList(), anyList());
    }

    @Test
    void sourceGoneDuringCopyFallsBackToLocalFrames() throws Exception {
        var text = subtitle();
        var source = source(text);
        when(subtitles.select(any(), any(), any())).thenReturn(text);
        when(reuse.plan(media)).thenReturn(new FixedMaterialReuseService.ReusePlan(SHA, List.of(source), ASR));
        when(reuse.wholeCandidate(any(), eq(text))).thenReturn(source);
        when(materials.copyFrames(any(), eq(source)))
                .thenThrow(new FixedMaterialStore.ReuseSourceUnavailableException(new IllegalStateException("gone")));

        var material = service.prepare(7L, "source", "trace", "attempt", () -> { }, claim());

        assertEquals(List.of(), material.frames());
        verify(service).runCommand(anyList(), anyList());
        verify(transcription, never()).transcribe(anyString(), any(), any(), any(Runnable.class));
    }

    @Test
    void unknownCopyWriteDoesNotStartLocalFrames() throws Exception {
        var text = subtitle();
        var source = source(text);
        when(subtitles.select(any(), any(), any())).thenReturn(text);
        when(reuse.plan(media)).thenReturn(new FixedMaterialReuseService.ReusePlan(SHA, List.of(source), ASR));
        when(reuse.wholeCandidate(any(), eq(text))).thenReturn(source);
        when(materials.copyFrames(any(), eq(source)))
                .thenThrow(new FixedMaterialStore.ReuseTargetWriteUnknownException(
                        new IllegalStateException("timeout")));

        assertThrows(FixedMaterialStore.ReuseTargetWriteUnknownException.class,
                () -> service.prepare(7L, "source", "trace", "attempt", () -> { }, claim()));
        verify(service, never()).runCommand(anyList(), anyList());
    }

    @Test
    void reusedSubtitleKeepsSourceTrackAlongsideTargetSelectionDiagnostics() throws Exception {
        var sourceText = new FixedMediaMaterials.TextMaterial("SUBTITLE", "zh-CN", "manual", "CUE", "json",
                "{\"body\":[]}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                List.of(new FixedMediaMaterials.TextObservation(0, 1000, "原文", "原文", "CUE", "VALID")),
                List.of(new FixedMediaMaterials.TrackAttempt("source-track", "ADOPTED")));
        var localSelection = new FixedMediaMaterials.TextMaterial("NONE", null, null, "UNKNOWN", null, null,
                List.of(), List.of(new FixedMediaMaterials.TrackAttempt("target-track", "REJECTED", "INVALID_SUBTITLE")));
        var source = source(sourceText);
        when(subtitles.select(any(), any(), any())).thenReturn(localSelection);
        when(reuse.plan(media)).thenReturn(new FixedMaterialReuseService.ReusePlan(SHA, List.of(source), ASR));
        when(reuse.textCandidate(any(), eq(localSelection))).thenReturn(sourceText);
        when(reuse.wholeCandidate(any(), eq(localSelection))).thenReturn(null);

        var material = service.prepare(7L, "source", "trace", "attempt", () -> { }, claim());

        assertEquals(List.of(
                new FixedMediaMaterials.TrackAttempt("target-track", "REJECTED", "INVALID_SUBTITLE"),
                new FixedMediaMaterials.TrackAttempt("source-track", "ADOPTED", null)),
                material.text().attempts());
    }

    @Test
    void boundedSelectionWaitFallsBackToLocalFrames() throws Exception {
        var text = subtitle();
        var source = source(text);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "reuseSourceWaitMs", 50L);
        when(subtitles.select(any(), any(), any())).thenAnswer(call -> {
            Thread.sleep(300);
            return text;
        });
        when(reuse.plan(media)).thenReturn(new FixedMaterialReuseService.ReusePlan(SHA, List.of(source), ASR));
        when(reuse.wholeCandidate(any(), any())).thenReturn(source);

        var material = service.prepare(7L, "source", "trace", "attempt", () -> { }, claim());

        assertEquals(List.of(), material.frames());
        verify(materials, never()).copyFrames(any(), any());
        verify(service).runCommand(anyList(), anyList());
    }

    @Test
    void completeAsrCandidateAvoidsTranscriptionWhenNoSubtitleExists() throws Exception {
        var asrText = new FixedMediaMaterials.TextMaterial("ASR", null, null, "FRAGMENT", null, null,
                List.of(new FixedMediaMaterials.TextObservation(0, 1000, "raw", "raw", "FRAGMENT", "VALID")),
                List.of(), ASR);
        var source = source(asrText);
        when(subtitles.select(any(), any(), any()))
                .thenReturn(new FixedMediaMaterials.TextMaterial("NONE", null, null, "UNKNOWN", null, null,
                        List.of(), List.of()));
        when(reuse.plan(media)).thenReturn(new FixedMaterialReuseService.ReusePlan(SHA, List.of(source), ASR));
        when(reuse.textCandidate(any(), any())).thenReturn(asrText);
        when(reuse.wholeCandidate(any(), any())).thenReturn(null);

        var material = service.prepare(7L, "source", "trace", "attempt", () -> { }, claim());

        assertEquals("ASR", material.text().kind());
        verify(transcription, never()).transcribe(anyString(), any(), any(), any(Runnable.class));
    }

    @Test
    void singleThreadAsrExecutorPreparesWithoutSelfPoolStarvationDeadlock() throws Exception {
        ThreadPoolTaskExecutor singleThreadAsr = new ThreadPoolTaskExecutor();
        singleThreadAsr.setCorePoolSize(1);
        singleThreadAsr.setMaxPoolSize(1);
        singleThreadAsr.setQueueCapacity(0);
        singleThreadAsr.setThreadNamePrefix("asr-single-");
        singleThreadAsr.initialize();
        try {
            VideoContextService singleThreadService = spy(new VideoContextService(
                    transcription, ocr, minio, singleThreadAsr, ocrExecutor,
                    mock(AgentTelemetry.class), lifecycle, subtitles, new ObjectMapper(), reuse, materials));
            doNothing().when(singleThreadService).runCommand(anyList(), anyList());

            java.util.concurrent.atomic.AtomicReference<Thread> subtitleThread =
                    new java.util.concurrent.atomic.AtomicReference<>();
            java.util.concurrent.atomic.AtomicReference<Thread> asrThread =
                    new java.util.concurrent.atomic.AtomicReference<>();
            when(subtitles.select(any(), any(), any())).thenAnswer(call -> {
                subtitleThread.set(Thread.currentThread());
                Thread.sleep(30);
                return new FixedMediaMaterials.TextMaterial("NONE", null, null, "UNKNOWN", null, null,
                        List.of(), List.of());
            });
            when(reuse.plan(media)).thenReturn(null);
            when(transcription.transcribe(anyString(), any(), any(), any(Runnable.class))).thenAnswer(call -> {
                asrThread.set(Thread.currentThread());
                return List.of(new TranscriptSegment(0, 1000, "转写文本", "FRAGMENT", "VALID"));
            });
            when(transcription.asrProcessing(anyList())).thenReturn(ASR);

            FixedMediaMaterials material = assertTimeoutPreemptively(java.time.Duration.ofSeconds(5),
                    () -> singleThreadService.prepare(7L, "source", "trace", "attempt", () -> { }, claim()));

            assertEquals("ASR", material.text().kind());
            assertNotNull(subtitleThread.get());
            assertSame(subtitleThread.get(), asrThread.get(), "字幕选源与 ASR 应在同一 asrExecutor 任务中顺序执行");
            assertEquals(1L, singleThreadAsr.getThreadPoolExecutor().getTaskCount(),
                    "单次 prepare 应仅向 asrExecutor 提交 1 个合并任务，避免同池嵌套等待死锁");
            verify(transcription).transcribe(anyString(), any(), any(), any(Runnable.class));
        } finally {
            singleThreadAsr.shutdown();
        }
    }
}
