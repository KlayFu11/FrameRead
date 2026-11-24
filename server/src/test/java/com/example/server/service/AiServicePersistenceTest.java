package com.example.server.service;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.example.server.dto.*;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.service.mode.ModeRegistry;
import com.example.server.utils.DeepSeekUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiServicePersistenceTest {
    @Test
    void replayingOwnResultPreservesTheOriginalEvidenceFrameReferences() {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        MediaFile media = new MediaFile(); media.setId(7L); media.setFilePath("source");
        when(mapper.selectById(7L)).thenReturn(media);
        AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
        VideoContext context = new VideoContext("source", "", List.of(
                new VideoContext.VideoSegment(0, 1000, "transcript", List.of(), List.of("frames/original.jpg"))));
        when(checkpoints.loadContext(7L)).thenReturn(context);
        AiService service = new AiService(mapper, mock(VideoContextService.class),
                mock(LongVideoContextService.class), mock(AgentLoopService.class), checkpoints, mock(AgentTelemetry.class),
                mock(MediaService.class), mock(TaskEventService.class), mock(RedissonClient.class),
                mock(StringRedisTemplate.class), mock(ModeRegistry.class), mock(DeepSeekUtils.class), new ObjectMapper(), activeLifecycle(media), mock(FixedMaterialStore.class), mock(RetrievalSnapshotService.class));
        AgentState result = new AgentState("goal", null,
                new AnalysisResult("summary", List.of("done"), List.of(), List.of(), List.of()), null, 1);

        assertTrue(service.reuseResult(7L, 7L, result, AnalysisMode.GENERAL));
        verify(checkpoints, never()).saveContext(anyLong(), any(VideoContext.class));
        assertFalse(service.reuseResult(7L, 8L, result, AnalysisMode.GENERAL));
        when(checkpoints.loadContext(8L)).thenReturn(context);
        assertFalse(service.reuseResult(7L, 8L, result, AnalysisMode.GENERAL));
        verify(checkpoints, never()).saveContext(anyLong(), any(VideoContext.class));
    }

    @Test
    void savesSummarySeparatelyAndOnlyFillsMissingTranscript() {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
        AgentLoopService loop = mock(AgentLoopService.class);
        MediaFile oldSnapshot = new MediaFile();
        oldSnapshot.setId(7L);
        oldSnapshot.setUserId(3L);
        oldSnapshot.setFilename("original.mp4");
        oldSnapshot.setTranscriptText("stale transcript");
        when(mapper.selectById(7L)).thenReturn(oldSnapshot);
        VideoContext context = new VideoContext("source", "goal", List.of(
                new VideoContext.VideoSegment(0, 1000, "context transcript", List.of(), List.of())));
        when(checkpoints.loadContext(7L)).thenReturn(context);
        AgentState result = new AgentState("goal", null,
                new AnalysisResult("summary", List.of("done"), List.of(), List.of(), List.of()), null, 1);
        when(loop.run(eq(7L), any(VideoContext.class), any())).thenReturn(result);
        AiService service = new AiService(mapper, mock(VideoContextService.class),
                mock(LongVideoContextService.class), loop, checkpoints, mock(AgentTelemetry.class),
                mock(MediaService.class), mock(TaskEventService.class), mock(RedissonClient.class),
                mock(StringRedisTemplate.class), mock(ModeRegistry.class), mock(DeepSeekUtils.class), new ObjectMapper(), activeLifecycle(oldSnapshot), mock(FixedMaterialStore.class), mock(RetrievalSnapshotService.class));

        service.asyncAnalyze(7L, "goal", AnalysisMode.GENERAL);

        ArgumentCaptor<MediaFile> summary = ArgumentCaptor.forClass(MediaFile.class);
        verify(mapper).updateById(summary.capture());
        assertEquals(result.result().toMarkdown(), summary.getValue().getAiSummary());
        assertNull(summary.getValue().getTranscriptText());
        assertNull(summary.getValue().getFilename());
        ArgumentCaptor<MediaFile> transcript = ArgumentCaptor.forClass(MediaFile.class);
        ArgumentCaptor<Wrapper<MediaFile>> condition = ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper).update(transcript.capture(), condition.capture());
        assertTrue(transcript.getValue().getTranscriptText().contains("context transcript"));
        assertTrue(condition.getValue().getSqlSegment().contains("transcript_text IS NULL"));
        assertTrue(condition.getValue().getSqlSegment().contains("id ="));
    }

    @Test
    void durableCompletionLeavesMediaSummaryToTheSequencedProjectionAndOnlyBackfillsTranscript() {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        MediaFile media = new MediaFile();
        media.setId(7L);
        media.setUserId(3L);
        MediaLifecycleService lifecycle = activeLifecycle(media);
        AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
        VideoContext context = new VideoContext("source", "goal", List.of(
                new VideoContext.VideoSegment(0, 1000, "context transcript", List.of(), List.of())));
        when(checkpoints.loadContext(7L)).thenReturn(context);
        AgentLoopService loop = mock(AgentLoopService.class);
        AgentState result = new AgentState("goal", null,
                new AnalysisResult("summary", List.of("done"), List.of(), List.of(), List.of()), null, 1);
        when(loop.run(eq(7L), any(VideoContext.class), any(), any())).thenReturn(result);
        RetrievalSnapshotService retrieval = mock(RetrievalSnapshotService.class);
        when(retrieval.executionBudget(any())).thenReturn(mock(AgentExecutionBudget.Scope.class));
        when(retrieval.fingerprint(any())).thenReturn("fingerprint");
        AnalysisWorkService work = mock(AnalysisWorkService.class);
        SummaryProjectionService summaries = mock(SummaryProjectionService.class);
        FixedMaterialStore.Execution execution =
                new FixedMaterialStore.Execution(7L, "work:v2:GENERAL:hash", "admission", "execution", Long.MAX_VALUE);
        when(summaries.recordPending(execution)).thenReturn(5L);
        doAnswer(call -> {
            ((java.util.function.LongSupplier) call.getArgument(1)).getAsLong();
            return null;
        }).when(work).completeWithSummary(eq(execution), any());
        AiService service = new AiService(mapper, mock(VideoContextService.class),
                mock(LongVideoContextService.class), loop, checkpoints, mock(AgentTelemetry.class),
                mock(MediaService.class), mock(TaskEventService.class), mock(RedissonClient.class),
                mock(StringRedisTemplate.class), mock(ModeRegistry.class), mock(DeepSeekUtils.class), new ObjectMapper(),
                lifecycle, mock(FixedMaterialStore.class), retrieval, work, summaries);

        service.asyncAnalyze(7L, "goal", AnalysisMode.GENERAL, execution);

        verify(work).completeWithSummary(eq(execution), any());
        verify(summaries).recordPending(execution);
        verify(checkpoints).saveResult(eq(execution), eq(result), eq(AnalysisMode.GENERAL));
        // 媒体摘要必须由带序号保护的投影应用，不能在这里直接覆写 ai_summary。
        verify(mapper, never()).updateById(any(MediaFile.class));
        ArgumentCaptor<MediaFile> transcript = ArgumentCaptor.forClass(MediaFile.class);
        verify(mapper).update(transcript.capture(), any(Wrapper.class));
        assertTrue(transcript.getValue().getTranscriptText().contains("context transcript"));
        assertNull(transcript.getValue().getAiSummary());
    }

    private MediaLifecycleService activeLifecycle(MediaFile media) {
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        when(lifecycle.requireActive(7L)).thenReturn(media);
        when(lifecycle.isActive(anyLong())).thenReturn(true);
        doAnswer(call -> { ((Runnable) call.getArgument(1)).run(); return null; })
                .when(lifecycle).writeRuntimeProjection(anyLong(), any());
        when(lifecycle.withActiveMedia(eq(7L), any())).thenAnswer(call ->
                ((java.util.function.Supplier<?>) call.getArgument(1)).get());
        return lifecycle;
    }

    @Test
    void deletionDuringAgentRunPreventsSummaryAndTranscriptWriteback() {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        MediaFile media = new MediaFile(); media.setId(7L);
        MediaLifecycleService lifecycle = activeLifecycle(media);
        AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
        VideoContext context = new VideoContext("source", "goal", List.of());
        when(checkpoints.loadContext(7L)).thenReturn(context);
        AgentLoopService loop = mock(AgentLoopService.class);
        AgentState result = new AgentState("goal", null,
                new AnalysisResult("summary", List.of("done"), List.of(), List.of(), List.of()), null, 1);
        when(loop.run(eq(7L), any(VideoContext.class), any())).thenAnswer(call -> {
            doThrow(new java.util.NoSuchElementException("deleted")).when(lifecycle).withActiveMedia(eq(7L), any());
            return result;
        });
        AiService service = new AiService(mapper, mock(VideoContextService.class),
                mock(LongVideoContextService.class), loop, checkpoints, mock(AgentTelemetry.class),
                mock(MediaService.class), mock(TaskEventService.class), mock(RedissonClient.class),
                mock(StringRedisTemplate.class), mock(ModeRegistry.class), mock(DeepSeekUtils.class), new ObjectMapper(), lifecycle, mock(FixedMaterialStore.class), mock(RetrievalSnapshotService.class));

        assertThrows(IllegalStateException.class, () -> service.asyncAnalyze(7L, "goal"));

        verify(mapper, never()).updateById(any(MediaFile.class));
        verify(mapper, never()).update(any(MediaFile.class), any(Wrapper.class));
    }
}
