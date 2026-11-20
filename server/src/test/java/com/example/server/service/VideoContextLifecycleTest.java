package com.example.server.service;

import com.example.server.dto.TranscriptSegment;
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
    private final ThreadPoolTaskExecutor asrExecutor = new ThreadPoolTaskExecutor();
    private final ThreadPoolTaskExecutor ocrExecutor = new ThreadPoolTaskExecutor();
    private VideoContextService service;

    @BeforeEach
    void setup() throws Exception {
        asrExecutor.initialize();
        ocrExecutor.initialize();
        SegmentedTranscriptionService transcription = mock(SegmentedTranscriptionService.class);
        when(transcription.transcribe(anyString(), any(Path.class), anyString()))
                .thenReturn(List.of(new TranscriptSegment(0, 60_000, "valid transcript")));
        when(minio.readableSource("video.mp4")).thenReturn("video.mp4");
        when(minio.objectUrl(anyString())).thenAnswer(call -> "http://minio/videos/" + call.getArgument(0));
        when(lifecycle.reserveResource(eq(7L), any(), any())).thenReturn("one", "two");
        when(ocr.recognize(any(File.class))).thenReturn("frame evidence");
        service = spy(new VideoContextService(transcription, ocr, minio, asrExecutor, ocrExecutor,
                mock(AgentTelemetry.class), lifecycle));
        // 只替换 FFmpeg 进程边界，帧处理、异步分支及上下文合并均执行真实代码。
        doAnswer(call -> {
            List<String> command = call.getArgument(0);
            String pattern = command.getLast();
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
        when(lifecycle.reserveResource(eq(7L), any(), any())).thenThrow(deleted);
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> service.build(7L, "video.mp4", "goal", "trace"));
        assertCause(failure, deleted);
        verify(ocr, times(1)).recognize(any(File.class));
        verify(minio, never()).uploadLocalObject(any(), anyString());
        verify(lifecycle, never()).settleResource(anyLong(), anyString());
    }

    @Test
    void settlementFailureStopsBeforeTheSecondFrameEvenWithAValidTranscript() throws Exception {
        IllegalStateException database = new IllegalStateException("database unavailable");
        doThrow(database).when(lifecycle).settleResource(7L, "one");
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> service.build(7L, "video.mp4", "goal", "trace"));
        assertCause(failure, database);
        verify(ocr, times(1)).recognize(any(File.class));
        verify(minio, times(1)).uploadLocalObject(any(), anyString());
        verify(lifecycle, times(1)).reserveResource(eq(7L), any(), any());
    }

    @Test
    void anObjectUploadFailureStillAllowsTimestampEvidenceAndSettlesBothFrames() throws Exception {
        doThrow(new IOException("object store offline")).when(minio).uploadLocalObject(any(), anyString());
        var context = service.build(7L, "video.mp4", "goal", "trace");
        assertEquals("valid transcript", context.transcriptText());
        assertEquals(List.of("video.mp4#timestampMs=0", "video.mp4#timestampMs=30000"),
                context.segments().getFirst().evidenceFrames());
        verify(ocr, times(2)).recognize(any(File.class));
        verify(lifecycle).settleResource(7L, "one");
        verify(lifecycle).settleResource(7L, "two");
    }

    private void assertCause(Throwable failure, Throwable expected) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause == expected) return;
        }
        fail("原始生命周期失败必须保留在 cause 链中");
    }
}
