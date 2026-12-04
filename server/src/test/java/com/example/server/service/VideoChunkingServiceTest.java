package com.example.server.service;

import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.utils.DeepSeekUtils;
import com.example.server.utils.EmbeddingUtils;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class VideoChunkingServiceTest {

    @Test
    void partitionUsesBoundedFiveMinuteWindowsWithoutCallingProviders() {
        DeepSeekUtils deepSeek = mock(DeepSeekUtils.class);
        EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
        VideoChunkingService service = new VideoChunkingService(
                deepSeek, embeddings, mock(AgentTelemetry.class));

        VideoContext.VideoSegment late = new VideoContext.VideoSegment(
                600_000, 610_000, "第三段", List.of(), List.of());
        VideoContext.VideoSegment middle = new VideoContext.VideoSegment(
                300_000, 310_000, "第二段", List.of(), List.of());
        VideoContext.VideoSegment first = new VideoContext.VideoSegment(
                1_000, 2_000, "第一段", List.of(), List.of());

        List<VideoChunk> chunks = service.partition(List.of(late, first, middle));

        assertEquals(List.of(0L, 300_000L, 600_000L),
                chunks.stream().map(VideoChunk::startTime).toList());
        assertEquals(List.of(first), chunks.get(0).rawSegments());
        assertEquals(List.of(middle), chunks.get(1).rawSegments());
        assertEquals(List.of(late), chunks.get(2).rawSegments());
        verify(deepSeek, never()).summarizeChunk(chunks.get(0).rawSegments());
        verify(embeddings, never()).embed(anyString());
    }

    @Test
    void vectorProviderFailureFallsBackToLocalChunkWithoutHidingBudgetFailure() {
        DeepSeekUtils deepSeek = mock(DeepSeekUtils.class);
        EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
        AgentTelemetry telemetry = mock(AgentTelemetry.class);
        VideoChunkingService service = new VideoChunkingService(deepSeek, embeddings, telemetry);
        VideoChunk chunk = new VideoChunk(0, 300_000, "前序遍历", List.of("二叉树"), List.of(), List.of());

        when(embeddings.embed(anyString())).thenThrow(new IllegalStateException("embedding offline"));
        VideoChunk local = service.vectorize(chunk);
        assertEquals(List.of(), local.embedding());
        verify(telemetry).incrementCurrent("embeddingFallbacks", 1);

        AgentExecutionBudget.DeadlineExceededException budget =
                new AgentExecutionBudget.DeadlineExceededException("budget exhausted");
        doThrow(budget).when(embeddings).embed(anyString());
        assertThrows(AgentExecutionBudget.DeadlineExceededException.class, () -> service.vectorize(chunk));

        doThrow(new IllegalStateException("Embedding API failed: 401")).when(embeddings).embed(anyString());
        assertEquals(List.of(), service.vectorize(chunk).embedding());
        doThrow(new SecurityException("media authorization lost")).when(embeddings).embed(anyString());
        assertThrows(SecurityException.class, () -> service.vectorize(chunk));
    }

    @Test
    void oversizedSingleCueIsBoundedOnlyInTheModelViewWithoutChangingSavedEvidence() {
        DeepSeekUtils model = mock(DeepSeekUtils.class);
        var service = new VideoChunkingService(model, mock(EmbeddingUtils.class), mock(AgentTelemetry.class));
        var original = new VideoContext.VideoSegment(7000, 32000, "证据".repeat(15000), List.of(), List.of());
        var chunk = service.partition(List.of(original)).getFirst();
        when(model.summarizeChunk(org.mockito.ArgumentMatchers.anyList()))
                .thenReturn(new VideoChunk.ChunkSummary("摘要", List.of()));
        var result = service.summarize(chunk);
        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<List<VideoContext.VideoSegment>> input = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(model).summarizeChunk(input.capture());
        org.junit.jupiter.api.Assertions.assertTrue(input.getValue().getFirst().transcript().length() < 12000);
        assertEquals(7000, input.getValue().getFirst().startMs());
        assertEquals(32000, input.getValue().getFirst().endMs());
        assertEquals(original, result.rawSegments().getFirst());
        assertEquals(30000, result.rawSegments().getFirst().transcript().length());
    }
}
