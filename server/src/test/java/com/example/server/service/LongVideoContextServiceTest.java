package com.example.server.service;

import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.dto.EvidenceSearchResult;
import com.example.server.dto.RetrievalBinding;
import com.example.server.dto.RetrievalSnapshot;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LongVideoContextServiceTest {

    @Test
    void queryWithoutSnapshotPartitionsLocallyWithoutBuildingOrPersistingDerivedDocuments() {
        AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
        VideoChunkingService chunking = mock(VideoChunkingService.class);
        VideoEvidenceRetrievalService retrieval = mock(VideoEvidenceRetrievalService.class);
        LongVideoContextService service = new LongVideoContextService(
                mock(AgentTelemetry.class), checkpoints, chunking, retrieval);

        List<VideoContext.VideoSegment> segments = List.of(new VideoContext.VideoSegment(
                0, 360_000, "二叉树前序遍历", List.of(), List.of()));
        VideoContext context = new VideoContext("lesson.mp4", "二叉树", segments);
        List<VideoChunk> partitioned = List.of(new VideoChunk(
                0, 300_000, "", List.of(), segments, List.of()));
        when(chunking.partition(segments)).thenReturn(partitioned);
        when(chunking.build(any())).thenReturn(partitioned);
        when(retrieval.searchDetailedLocal("二叉树", context, partitioned))
                .thenReturn(new EvidenceSearchResult(List.of(), "LOCAL_KEYWORD", List.of("NO_MATCH")));

        assertEquals(List.of(), service.searchEvidence(42L, context));

        verify(chunking).partition(segments);
        verify(chunking, never()).build(any());
        verify(checkpoints, never()).loadChunks(42L);
        verify(checkpoints, never()).saveChunks(anyLong(), any());
        verify(retrieval, never()).index(anyLong(), any());
    }

    @Test
    void analysisConsumesMatchingPublishedSnapshotWithoutRepartitioningOrWriting() {
        AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
        VideoChunkingService chunking = mock(VideoChunkingService.class);
        VideoEvidenceRetrievalService retrieval = mock(VideoEvidenceRetrievalService.class);
        LongVideoContextService service = new LongVideoContextService(
                mock(AgentTelemetry.class), checkpoints, chunking, retrieval);

        String fingerprint = "a".repeat(64);
        VideoContext.MaterialBinding materialBinding = new VideoContext.MaterialBinding(
                fingerprint, "media:42", "PLATFORM_SUBTITLE", "WORD");
        List<VideoContext.VideoSegment> segments = List.of(new VideoContext.VideoSegment(
                0, 360_000, "二叉树前序遍历", List.of(), List.of()));
        VideoContext context = new VideoContext("lesson.mp4", "二叉树", segments, materialBinding);
        List<VideoChunk> snapshotChunks = List.of(new VideoChunk(
                0, 300_000, "前序遍历", List.of("二叉树"), segments, List.of()));
        RetrievalBinding binding = new RetrievalBinding(42L, fingerprint, "s5-v1", "generation-1");
        RetrievalSnapshot snapshot = new RetrievalSnapshot(binding, snapshotChunks, false, "LOCAL_ONLY");
        when(retrieval.retrieveOverviewLocal("二叉树", snapshotChunks)).thenReturn(segments);

        VideoContext selected = service.selectRelevant(42L, context, snapshot);

        assertEquals(segments, selected.segments());
        verify(retrieval).retrieveOverviewLocal("二叉树", snapshotChunks);
        verify(chunking, never()).partition(any());
        verify(chunking, never()).build(any());
        verify(checkpoints, never()).loadChunks(anyLong());
        verify(checkpoints, never()).saveChunks(anyLong(), any());
        verify(retrieval, never()).index(anyLong(), any());
    }

    @Test
    void oversizedOverviewSamplesTheWholeTimelineInsteadOfOnlyThePrefix() {
        AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
        VideoChunkingService chunking = mock(VideoChunkingService.class);
        VideoEvidenceRetrievalService retrieval = mock(VideoEvidenceRetrievalService.class);
        LongVideoContextService service = new LongVideoContextService(
                mock(AgentTelemetry.class), checkpoints, chunking, retrieval);

        String text = "证据".repeat(4_000);
        List<VideoContext.VideoSegment> segments = List.of(
                new VideoContext.VideoSegment(0, 60_000, text, List.of(), List.of()),
                new VideoContext.VideoSegment(60_000, 120_000, text, List.of(), List.of()),
                new VideoContext.VideoSegment(120_000, 180_000, text, List.of(), List.of()),
                new VideoContext.VideoSegment(180_000, 240_000, text, List.of(), List.of()),
                new VideoContext.VideoSegment(240_000, 360_000, text, List.of(), List.of()));
        VideoContext context = new VideoContext("lesson.mp4", "概览", segments);
        String fingerprint = "b".repeat(64);
        RetrievalBinding binding = new RetrievalBinding(42L, fingerprint, "s5-v1", "generation-1");
        List<VideoChunk> chunks = List.of(new VideoChunk(
                0, 300_000, "概览", List.of(), segments, List.of()));
        RetrievalSnapshot snapshot = new RetrievalSnapshot(binding, chunks, false, "LOCAL_ONLY");
        when(retrieval.retrieveOverviewLocal("概览", chunks)).thenReturn(segments);

        VideoContext selected = service.selectRelevant(42L, context, snapshot);

        assertEquals(3, selected.segments().size());
        assertTrue(selected.segments().stream().anyMatch(segment -> segment.startMs() == 240_000),
                "概览超预算时仍必须覆盖时间轴尾部");
        assertTrue(selected.segments().stream().anyMatch(segment -> segment.startMs() == 120_000),
                "预算允许时应保留更多时间轴采样点");
    }

    @Test
    void defaultAnalysisEntryPointLoadsThePublishedSnapshotReadOnly() {
        AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
        VideoChunkingService chunking = mock(VideoChunkingService.class);
        VideoEvidenceRetrievalService retrieval = mock(VideoEvidenceRetrievalService.class);
        RetrievalSnapshotService snapshots = mock(RetrievalSnapshotService.class);
        LongVideoContextService service = new LongVideoContextService(
                mock(AgentTelemetry.class), checkpoints, chunking, retrieval, snapshots);

        String fingerprint = "c".repeat(64);
        VideoContext context = new VideoContext("lesson.mp4", "二叉树", List.of(
                new VideoContext.VideoSegment(0, 360_000, "二叉树前序遍历", List.of(), List.of())),
                new VideoContext.MaterialBinding(fingerprint, "media:42", "ASR", "FRAGMENT"));
        List<VideoChunk> chunks = List.of(new VideoChunk(
                0, 300_000, "前序遍历", List.of("二叉树"), context.segments(), List.of()));
        RetrievalBinding binding = new RetrievalBinding(42L, fingerprint, "s5-v1", "generation-1");
        RetrievalSnapshot snapshot = new RetrievalSnapshot(binding, chunks, false, "LOCAL_ONLY");
        when(snapshots.load(42L, context)).thenReturn(snapshot);
        when(retrieval.retrieveOverviewLocal("二叉树", chunks)).thenReturn(context.segments());

        service.selectRelevant(42L, context);

        verify(snapshots).load(42L, context);
        verify(chunking, never()).partition(any());
        verify(checkpoints, never()).loadChunks(anyLong());
        verify(checkpoints, never()).saveChunks(anyLong(), any());
    }
}
