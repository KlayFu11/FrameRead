package com.example.server.service;

import com.example.server.dto.TranscriptSegment;
import com.example.server.entity.MediaFile;
import com.example.server.utils.MinioUtils;
import com.example.server.utils.OcrUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.NoSuchElementException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class VideoContextLifecycleTest {
    private final MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
    private final MinioUtils minio = mock(MinioUtils.class);
    private final OcrUtils ocr = mock(OcrUtils.class);
    private final SegmentedTranscriptionService transcription = mock(SegmentedTranscriptionService.class);
    private final ThreadPoolTaskExecutor asrExecutor = new ThreadPoolTaskExecutor();
    private final ThreadPoolTaskExecutor ocrExecutor = new ThreadPoolTaskExecutor();
    private VideoContextService service;

    @BeforeEach
    void setup() throws Exception {
        asrExecutor.initialize();
        ocrExecutor.initialize();
        MediaFile media = new MediaFile();
        media.setId(7L);
        media.setSourceType("LOCAL_UPLOAD");
        media.setSourceSha256("a".repeat(64));
        when(lifecycle.requireActive(7L)).thenReturn(media);
        when(transcription.transcribe(anyString(), any(Path.class), anyString(), any(Runnable.class)))
                .thenReturn(List.of(new TranscriptSegment(0, 60_000, "valid transcript")));
        when(minio.readableSource("video.mp4")).thenReturn("video.mp4");
        when(minio.objectUrl(anyString())).thenAnswer(call -> "http://minio/videos/" + call.getArgument(0));
        when(lifecycle.reserveCandidate(eq(7L), anyString(), any(), any())).thenReturn("one", "two");
        when(ocr.recognize(any(File.class))).thenReturn("frame evidence");
        service = spy(new VideoContextService(transcription, ocr, minio, asrExecutor, ocrExecutor,
                mock(AgentTelemetry.class), lifecycle));
        // 只替换 FFmpeg 进程边界，帧处理、异步分支及上下文合并均执行真实代码。
        doAnswer(call -> {
            List<String> command = call.getArgument(0);
            String pattern = command.getLast();
            List<Long> timestamps = call.getArgument(1);
            timestamps.addAll(List.of(1250L, 32750L));
            for (int frame = 1; frame <= 2; frame++) {
                BufferedImage image = new BufferedImage(9, 8, BufferedImage.TYPE_INT_RGB);
                for (int y = 0; y < 8; y++) for (int x = 0; x < 9; x++) {
                    int value = frame == 1 ? 0 : 255 - x * 28;
                    image.setRGB(x, y, value * 0x010101);
                }
                ImageIO.write(image, "png", Path.of(pattern.replace("%06d", "00000" + frame)).toFile());
            }
            return null;
        }).when(service).runCommand(anyList(), anyList());
    }

    @AfterEach
    void shutdown() {
        asrExecutor.shutdown();
        ocrExecutor.shutdown();
    }

    @Test
    void deletionDuringReservationStopsTheFrameBranchAndCannotBecomeAsrOnlySuccess() throws Exception {
        NoSuchElementException deleted = new NoSuchElementException("文件不存在");
        when(lifecycle.reserveCandidate(eq(7L), anyString(), any(), any())).thenThrow(deleted);
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> service.build(7L, "video.mp4", "goal", "trace"));
        assertCause(failure, deleted);
        verify(ocr, times(1)).recognize(any(File.class));
        verify(minio, never()).uploadLocalObject(any(), anyString());
        verify(lifecycle, never()).settleCandidate(anyLong(), anyString(), anyBoolean());
    }

    @Test
    void lostAuthorizationSettlesTheInflightFrameButCannotStartAnotherFrame() throws Exception {
        var lost = new java.util.concurrent.atomic.AtomicBoolean();
        doAnswer(call -> { lost.set(true); return null; }).when(minio).uploadLocalObject(any(), anyString());
        assertThrows(FixedMaterialStore.MaterialCoordinationException.class,
                () -> service.prepare(7L, "video.mp4", "trace", "attempt", () -> {
                    if (lost.get()) throw new FixedMaterialStore.MaterialCoordinationException("EXECUTION_LOST");
                }));
        verify(ocr, times(1)).recognize(any());
        verify(minio, times(1)).uploadLocalObject(any(), anyString());
        verify(lifecycle).settleCandidate(7L, "one", true);
        verify(lifecycle, times(1)).reserveCandidate(eq(7L), eq("attempt"), any(), any());
    }

    @Test
    void settlementFailureStopsBeforeTheSecondFrameEvenWithAValidTranscript() throws Exception {
        IllegalStateException database = new IllegalStateException("database unavailable");
        doThrow(database).when(lifecycle).settleCandidate(7L, "one", true);
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> service.build(7L, "video.mp4", "goal", "trace"));
        assertCause(failure, database);
        verify(ocr, times(1)).recognize(any(File.class));
        verify(minio, times(1)).uploadLocalObject(any(), anyString());
        verify(lifecycle, times(1)).reserveCandidate(eq(7L), anyString(), any(), any());
    }

    @Test
    void anObjectUploadFailureRetainsOcrWithoutInventingImagesOrSettlingUnknownWrites() throws Exception {
        doThrow(new IOException("object store offline")).when(minio).uploadLocalObject(any(), anyString());
        var context = service.build(7L, "video.mp4", "goal", "trace");
        assertEquals("valid transcript", context.transcriptText());
        assertTrue(context.segments().stream().allMatch(s -> s.evidenceFrames().isEmpty()));
        assertEquals(List.of(1250L, 32750L), context.segments().stream()
                .filter(s -> !s.ocrTexts().isEmpty()).map(s -> s.startMs()).toList());
        verify(ocr, times(2)).recognize(any(File.class));
        verify(lifecycle).settleCandidate(7L, "one", false);
        verify(lifecycle).settleCandidate(7L, "two", false);
        verify(lifecycle, never()).settleCandidate(anyLong(), anyString(), eq(true));
        verify(minio, never()).removeFile(anyString());
    }

    @Test
    void ocrFailurePreservesRealFrameAndActualPts() throws Exception {
        when(ocr.recognize(any())).thenThrow(new IllegalStateException("OCR unavailable"));
        var material = service.prepare(7L, "video.mp4", "trace", "attempt");
        assertEquals(2, material.frames().size());
        assertEquals(1250, material.frames().getFirst().timestampMs());
        assertEquals("FAILED", material.frames().getFirst().ocrStatus());
        assertEquals("AVAILABLE", material.frames().getFirst().objectStatus());
        assertEquals(64, material.frames().getFirst().sha256().length());
        assertEquals("", material.context().userGoal());
        assertEquals(2, material.context().segments().stream().filter(s -> !s.evidenceFrames().isEmpty()).count());
        verify(lifecycle, times(2)).reserveCandidate(eq(7L), eq("attempt"), any(), any());
    }

    @Test
    void missingPtsNeverInventsFrameTimestamp() throws Exception {
        doAnswer(call -> {
            String pattern = ((List<String>) call.getArgument(0)).getLast();
            ImageIO.write(new BufferedImage(9, 8, BufferedImage.TYPE_INT_RGB), "png",
                    Path.of(pattern.replace("%06d", "000001")).toFile());
            return null;
        }).when(service).runCommand(anyList(), anyList());
        var material = service.prepare(7L, "video.mp4", "trace", "attempt");
        assertTrue(material.frames().isEmpty());
        assertEquals("valid transcript", material.context().transcriptText());
        verify(minio, never()).uploadLocalObject(any(), anyString());
    }

    @Test
    void failedTextAndOcrStillAllowRealFrameOnlyMaterials() throws Exception {
        when(transcription.transcribe(anyString(), any(), any(), any(Runnable.class))).thenThrow(new IllegalStateException("ASR failed"));
        when(ocr.recognize(any())).thenThrow(new IllegalStateException("OCR failed"));
        var material = service.prepare(7L, "video.mp4", "trace", "attempt");
        assertEquals("NONE", material.text().kind());
        assertEquals("", material.context().transcriptText());
        assertEquals(2, material.context().segments().size());
        assertTrue(material.context().segments().stream().allMatch(s -> s.startMs() == s.endMs() && s.evidenceFrames().size() == 1));
    }

    @Test
    void failedTextAndUnavailableFramesCannotBePublished() throws Exception {
        when(transcription.transcribe(anyString(), any(), any(), any(Runnable.class))).thenReturn(List.of());
        when(ocr.recognize(any())).thenThrow(new IllegalStateException("OCR failed"));
        doThrow(new IOException("unknown PUT result")).when(minio).uploadLocalObject(any(), anyString());
        assertThrows(IllegalStateException.class, () -> service.prepare(7L, "video.mp4", "trace", "attempt"));
        verify(minio, never()).removeFile(anyString());
        verify(lifecycle).settleCandidate(7L, "one", false);
        verify(lifecycle).settleCandidate(7L, "two", false);
    }

    private void assertCause(Throwable failure, Throwable expected) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause == expected) return;
        }
        fail("原始生命周期失败必须保留在 cause 链中");
    }
}
