package com.example.server.service;

import com.example.server.dto.EvidenceSearchResult;
import com.example.server.dto.RetrievalBinding;
import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoEvidenceHit;
import com.example.server.dto.VideoRetrievalIntent;
import com.example.server.utils.DeepSeekUtils;
import com.example.server.utils.EmbeddingUtils;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class VideoEvidenceRetrievalServiceTest {
    @Test
    void ocrPointKeepsActualFramePrecisionInsteadOfBorrowingTextCuePrecision() {
        DeepSeekUtils model = mock(DeepSeekUtils.class);
        EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
        var retrieval = service(model, embeddings, mock(QdrantVectorStore.class));
        var point = new VideoContext.VideoSegment(1234, 1234, "", List.of("索引"), List.of());
        var context = new VideoContext("video", "索引", List.of(point),
                new VideoContext.MaterialBinding("a".repeat(64), "media:fixed-materials", "PLATFORM_SUBTITLE", "CUE"));
        when(model.planRetrieval("索引")).thenReturn(new VideoRetrievalIntent("索引", List.of("索引"), List.of("索引")));
        when(embeddings.embed(anyString())).thenReturn(List.of());
        var result = retrieval.searchDetailedLocal("索引", context,
                List.of(new VideoChunk(0, 300000, "索引", List.of("索引"), List.of(point), List.of())));
        assertEquals(1, result.hits().size());
        assertEquals("OCR", result.hits().getFirst().source());
        assertEquals("FRAME_PTS", result.hits().getFirst().precision());
    }

    @Test
    void exactMatchDoesNotBorrowRelevanceFromAnotherCueInTheSameChunk() {
        DeepSeekUtils deepSeek = mock(DeepSeekUtils.class);
        EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
        VideoEvidenceRetrievalService service = service(deepSeek, embeddings, mock(QdrantVectorStore.class));
        VideoContext.VideoSegment match = new VideoContext.VideoSegment(0, 10_000, "事务保证一致性", List.of(), List.of());
        VideoContext.VideoSegment unrelated = new VideoContext.VideoSegment(20_000, 30_000, "今天天气晴朗", List.of(), List.of());
        when(deepSeek.planRetrieval("事务")).thenReturn(new VideoRetrievalIntent("事务", List.of("事务"), List.of()));
        when(embeddings.embed(anyString())).thenReturn(List.of());

        var result = service.searchDetailedLocal("事务", null, List.of(new VideoChunk(
                0, 300_000, "事务", List.of("事务"), List.of(match, unrelated), List.of())));

        assertEquals(List.of("事务保证一致性"), result.hits().stream().map(VideoEvidenceHit::transcript).toList());
    }

    @Test
    void positiveCosineAloneDoesNotMakeAnUnrelatedCueAnExactMatch() {
        DeepSeekUtils deepSeek = mock(DeepSeekUtils.class);
        EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
        VideoEvidenceRetrievalService service = service(deepSeek, embeddings, mock(QdrantVectorStore.class));
        VideoContext.VideoSegment unrelated = new VideoContext.VideoSegment(0, 10_000, "二叉树前序遍历", List.of(), List.of());
        when(deepSeek.planRetrieval("量子物理")).thenReturn(new VideoRetrievalIntent("量子物理", List.of("量子物理"), List.of()));
        when(embeddings.embed(anyString())).thenReturn(List.of(1.0, 0.0));
        when(deepSeek.matchRetrievalCandidates(eq("量子物理"), anyList())).thenReturn(List.of());

        var result = service.searchDetailedLocal("量子物理", null, List.of(new VideoChunk(
                0, 300_000, "前序遍历", List.of("二叉树"), List.of(unrelated), List.of(1.0, 0.1))));

        assertTrue(result.hits().isEmpty());
        assertTrue(result.warnings().contains("NO_MATCH"));
    }

    @Test
    void semanticRerankReturnsOnlyTheSelectedOriginalCueForASynonymQuery() {
        DeepSeekUtils deepSeek = mock(DeepSeekUtils.class);
        EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
        VideoEvidenceRetrievalService service = service(deepSeek, embeddings, mock(QdrantVectorStore.class));
        VideoContext.VideoSegment synonym = new VideoContext.VideoSegment(12_000, 19_000, "应用崩溃后恢复未提交的数据", List.of(), List.of());
        VideoContext.VideoSegment unrelated = new VideoContext.VideoSegment(25_000, 30_000, "今天天气晴朗", List.of(), List.of());
        when(deepSeek.planRetrieval("故障恢复")).thenReturn(new VideoRetrievalIntent("故障恢复", List.of("故障恢复"), List.of()));
        when(embeddings.embed(anyString())).thenReturn(List.of(1.0));
        when(deepSeek.matchRetrievalCandidates("故障恢复", List.of(synonym, unrelated))).thenReturn(List.of(0));

        var result = service.searchDetailedLocal("故障恢复", null, List.of(new VideoChunk(
                0, 300_000, "恢复机制", List.of(), List.of(synonym, unrelated), List.of(1.0))));

        assertEquals(1, result.hits().size());
        assertEquals(synonym.transcript(), result.hits().getFirst().transcript());
        assertEquals(synonym.startMs(), result.hits().getFirst().startMs());
        assertEquals(synonym.endMs(), result.hits().getFirst().endMs());
    }

    @Test
    void invalidRerankIndicesAndProviderFailureConservativelyKeepOnlyLexicalHits() {
        DeepSeekUtils deepSeek = mock(DeepSeekUtils.class);
        EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
        VideoEvidenceRetrievalService service = service(deepSeek, embeddings, mock(QdrantVectorStore.class));
        VideoContext.VideoSegment match = new VideoContext.VideoSegment(0, 10_000, "事务保证一致性", List.of(), List.of());
        VideoContext.VideoSegment unrelated = new VideoContext.VideoSegment(20_000, 30_000, "天气晴朗", List.of(), List.of());
        when(deepSeek.planRetrieval("事务")).thenReturn(new VideoRetrievalIntent("事务", List.of("事务"), List.of()));
        when(embeddings.embed(anyString())).thenReturn(List.of(1.0));
        when(deepSeek.matchRetrievalCandidates(eq("事务"), anyList()))
                .thenReturn(List.of(99)).thenThrow(new IllegalStateException("provider 401 API key"));
        List<VideoChunk> chunks = List.of(new VideoChunk(0, 300_000, "事务", List.of(), List.of(match, unrelated), List.of(1.0)));

        for (int attempt = 0; attempt < 2; attempt++) {
            var result = service.searchDetailedLocal("事务", null, chunks);
            assertEquals(List.of(match.transcript()), result.hits().stream().map(VideoEvidenceHit::transcript).toList());
            assertTrue(result.warnings().contains("RERANK_UNAVAILABLE"));
        }
    }

    @Test
    void embeddingProviderCredentialFailureFallsBackButMediaAuthorizationFailureDoesNot() {
        DeepSeekUtils deepSeek = mock(DeepSeekUtils.class);
        EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
        VideoEvidenceRetrievalService service = service(deepSeek, embeddings, mock(QdrantVectorStore.class));
        when(deepSeek.planRetrieval("事务")).thenReturn(new VideoRetrievalIntent("事务", List.of("事务"), List.of()));
        when(embeddings.embed(anyString())).thenThrow(new IllegalStateException("Embedding API key is not configured"))
                .thenThrow(new SecurityException("media ownership rejected"));
        List<VideoChunk> chunks = List.of(new VideoChunk(0, 300_000, "事务", List.of(), List.of(
                new VideoContext.VideoSegment(0, 10_000, "事务保证一致性", List.of(), List.of())), List.of()));

        assertEquals(1, service.searchDetailedLocal("事务", null, chunks).hits().size());
        assertThrows(SecurityException.class, () -> service.searchDetailedLocal("事务", null, chunks));
    }

    @Test
    void rerankCannotHideBudgetOrCoordinationFailure() {
        DeepSeekUtils deepSeek = mock(DeepSeekUtils.class);
        EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
        VideoEvidenceRetrievalService service = service(deepSeek, embeddings, mock(QdrantVectorStore.class));
        when(deepSeek.planRetrieval("故障恢复")).thenReturn(new VideoRetrievalIntent("故障恢复", List.of("故障恢复"), List.of()));
        when(embeddings.embed(anyString())).thenReturn(List.of(1.0));
        when(deepSeek.matchRetrievalCandidates(eq("故障恢复"), anyList()))
                .thenThrow(new IllegalStateException("wrapped", new AgentExecutionBudget.BudgetExceededException("exhausted")))
                .thenThrow(new FixedMaterialStore.MaterialCoordinationException("lost"));
        List<VideoChunk> chunks = List.of(new VideoChunk(0, 300_000, "崩溃恢复", List.of(), List.of(
                new VideoContext.VideoSegment(0, 10_000, "崩溃后恢复数据", List.of(), List.of())), List.of(1.0)));

        assertThrows(AgentExecutionBudget.BudgetExceededException.class,
                () -> service.searchDetailedLocal("故障恢复", null, chunks));
        assertThrows(FixedMaterialStore.MaterialCoordinationException.class,
                () -> service.searchDetailedLocal("故障恢复", null, chunks));
    }

    @Test
    void exactSearchReturnsEmptyWhenNoChunkHasARelevantEvidenceMatch() {
        DeepSeekUtils deepSeek = mock(DeepSeekUtils.class);
        EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
        QdrantVectorStore vectors = mock(QdrantVectorStore.class);
        VideoEvidenceRetrievalService service = service(deepSeek, embeddings, vectors);
        VideoContext.VideoSegment segment = new VideoContext.VideoSegment(
                0, 60_000, "二叉树前序遍历", List.of("根节点"), List.of());
        List<VideoChunk> chunks = List.of(new VideoChunk(
                0, 300_000, "前序遍历", List.of("二叉树"), List.of(segment), List.of()));
        when(deepSeek.planRetrieval("量子物理")).thenReturn(new VideoRetrievalIntent(
                "量子物理", List.of("量子物理"), List.of()));
        when(embeddings.embed(anyString())).thenReturn(List.of());

        var result = service.searchDetailed(null, 42L, "量子物理", null, chunks);

        assertTrue(result.hits().isEmpty());
        assertEquals("LOCAL_KEYWORD", result.retrievalMode());
        assertTrue(result.warnings().contains("NO_MATCH"));
    }

    @Test
    void hitKeepsMaterialPrecisionAndOnlyPublishesValidatedFrameLinks() {
        DeepSeekUtils deepSeek = mock(DeepSeekUtils.class);
        EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
        QdrantVectorStore vectors = mock(QdrantVectorStore.class);
        VideoEvidenceRetrievalService service = service(deepSeek, embeddings, vectors);
        String fingerprint = "b".repeat(64);
        RetrievalBinding retrievalBinding = new RetrievalBinding(42L, fingerprint, "s5-v1", "generation-1");
        VideoContext context = new VideoContext(
                "lesson.mp4", "根节点", List.of(new VideoContext.VideoSegment(
                120_000, 180_000, "前序遍历", List.of("根节点"),
                List.of("/media/frame/125000", "/media/frame/../private", "s3://private/object-key"))),
                new VideoContext.MaterialBinding(fingerprint, "media:42", "PLATFORM_SUBTITLE", "WORD"));
        VideoChunk chunk = new VideoChunk(0, 300_000, "前序遍历", List.of("根节点"),
                context.segments(), List.of());
        when(deepSeek.planRetrieval("根节点")).thenReturn(new VideoRetrievalIntent(
                "根节点", List.of("根节点"), List.of("根节点")));
        when(embeddings.embed(anyString())).thenReturn(List.of());

        var result = service.searchDetailed(retrievalBinding, 42L, "根节点", context, List.of(chunk));

        assertEquals(1, result.hits().size());
        VideoEvidenceHit hit = result.hits().get(0);
        assertEquals("PLATFORM_SUBTITLE+OCR", hit.source());
        assertEquals("WORD", hit.precision());
        assertEquals(List.of("/media/frame/125000"), hit.frames());
        assertFalse(hit.evidenceId().isBlank());
        assertEquals(64, hit.evidenceId().length());
        verify(embeddings).embed(anyString());
    }

    @Test
    void retrievalBudgetExhaustionIsTerminalInsteadOfBecomingKeywordFallback() {
        DeepSeekUtils deepSeek = mock(DeepSeekUtils.class);
        EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
        VideoEvidenceRetrievalService service = service(deepSeek, embeddings, mock(QdrantVectorStore.class));
        when(deepSeek.planRetrieval("二叉树")).thenThrow(
                new AgentExecutionBudget.DeadlineExceededException("budget exhausted"));

        assertThrows(AgentExecutionBudget.DeadlineExceededException.class,
                () -> service.searchDetailed(null, 42L, "二叉树", null, List.of(
                        new VideoChunk(0, 300_000, "前序遍历", List.of("二叉树"), List.of(), List.of()))));
    }

    @Test
    void exactSearchDoesNotCreatePlaceholderForAFrameWithoutTextEvidence() {
        DeepSeekUtils deepSeek = mock(DeepSeekUtils.class);
        EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
        VideoEvidenceRetrievalService service = service(deepSeek, embeddings, mock(QdrantVectorStore.class));
        VideoContext.VideoSegment frameOnly = new VideoContext.VideoSegment(
                125_000, 125_000, "", List.of(), List.of("/media/frame/125000"));
        when(deepSeek.planRetrieval("流程图")).thenReturn(new VideoRetrievalIntent(
                "流程图", List.of("流程图"), List.of()));
        when(embeddings.embed(anyString())).thenReturn(List.of());

        var result = service.searchDetailed(null, 42L, "流程图", null, List.of(new VideoChunk(
                0, 300_000, "流程图", List.of("流程图"), List.of(frameOnly), List.of())));

        assertTrue(result.hits().isEmpty());
    }

    @Test
    void overviewKeepsChronologicalCoverageThroughTheTailBeyondTheTopThreeChunks() {
        DeepSeekUtils deepSeek = mock(DeepSeekUtils.class);
        EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
        VideoEvidenceRetrievalService service = service(deepSeek, embeddings, mock(QdrantVectorStore.class));
        when(deepSeek.planRetrieval("概览")).thenReturn(new VideoRetrievalIntent(
                "概览", List.of(), List.of()));
        when(embeddings.embed(anyString())).thenReturn(List.of());
        List<VideoChunk> chunks = List.of(
                overviewChunk(0, "第一段"),
                overviewChunk(300_000, "第二段"),
                overviewChunk(600_000, "第三段"),
                overviewChunk(900_000, "尾部段落"));

        List<VideoContext.VideoSegment> result = service.retrieveOverviewLocal("概览", chunks);

        assertEquals(4, result.size());
        assertEquals("尾部段落", result.get(3).transcript());
    }

    @Test
    void localFallbackNeverQueriesLegacyMediaOnlyVectorPoints() {
        DeepSeekUtils deepSeek = mock(DeepSeekUtils.class);
        EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
        QdrantVectorStore vectors = mock(QdrantVectorStore.class);
        VideoEvidenceRetrievalService service = service(deepSeek, embeddings, vectors);
        when(deepSeek.planRetrieval("二叉树")).thenReturn(new VideoRetrievalIntent(
                "二叉树", List.of("二叉树"), List.of()));
        when(embeddings.embed(anyString())).thenReturn(List.of(1.0));
        VideoContext.VideoSegment segment = new VideoContext.VideoSegment(
                0, 60_000, "二叉树", List.of(), List.of());

        service.searchDetailedLocal("二叉树", null, List.of(new VideoChunk(
                0, 300_000, "二叉树", List.of("二叉树"), List.of(segment), List.of(1.0))));

        verifyNoInteractions(vectors);
    }

    @Test
    void disabledVectorStoreReportsLocalKeywordWithWarning() {
        DeepSeekUtils deepSeek = mock(DeepSeekUtils.class);
        EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
        QdrantVectorStore vectors = mock(QdrantVectorStore.class);
        VideoEvidenceRetrievalService service = service(deepSeek, embeddings, vectors);
        when(deepSeek.planRetrieval("二叉树")).thenReturn(new VideoRetrievalIntent(
                "二叉树", List.of("二叉树"), List.of()));
        when(embeddings.embed(anyString())).thenReturn(List.of(1.0, 0.0));
        when(vectors.enabled()).thenReturn(false);
        Fixture fixture = bindingFixture("二叉树");

        EvidenceSearchResult result = service.searchDetailed(fixture.binding(), fixture.mediaId(),
                "二叉树", fixture.context(), fixture.chunks());

        assertEquals("LOCAL_KEYWORD", result.retrievalMode());
        assertTrue(result.warnings().contains("VECTOR_UNAVAILABLE"));
        assertEquals(1, result.hits().size());
    }

    @Test
    void emptyVectorResultIsDegradedInsteadOfClaimingHybrid() {
        DeepSeekUtils deepSeek = mock(DeepSeekUtils.class);
        EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
        QdrantVectorStore vectors = mock(QdrantVectorStore.class);
        VideoEvidenceRetrievalService service = service(deepSeek, embeddings, vectors);
        when(deepSeek.planRetrieval("二叉树")).thenReturn(new VideoRetrievalIntent(
                "二叉树", List.of("二叉树"), List.of()));
        when(embeddings.embed(anyString())).thenReturn(List.of(1.0, 0.0));
        when(vectors.enabled()).thenReturn(true);
        Fixture fixture = bindingFixture("二叉树");
        when(vectors.search(eq(fixture.binding()), anyList(), anyInt())).thenReturn(List.of());

        EvidenceSearchResult result = service.searchDetailed(fixture.binding(), fixture.mediaId(),
                "二叉树", fixture.context(), fixture.chunks());

        assertEquals("LOCAL_KEYWORD", result.retrievalMode());
        assertTrue(result.warnings().contains("VECTOR_UNAVAILABLE"));
        assertEquals(1, result.hits().size());
    }

    @Test
    void keywordMatchInOcrTextIsAnExactMatchEvenWithoutVisualKeywords() {
        DeepSeekUtils deepSeek = mock(DeepSeekUtils.class);
        EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
        VideoEvidenceRetrievalService service = service(deepSeek, embeddings, mock(QdrantVectorStore.class));
        when(deepSeek.planRetrieval("流程图")).thenReturn(new VideoRetrievalIntent(
                "流程图", List.of("流程图"), List.of()));
        when(embeddings.embed(anyString())).thenReturn(List.of());
        VideoContext.VideoSegment segment = new VideoContext.VideoSegment(
                0, 10_000, "", List.of("系统架构流程图"), List.of("/media/frame/0"));

        var result = service.searchDetailedLocal("流程图", null, List.of(new VideoChunk(
                0, 300_000, "架构", List.of("架构"), List.of(segment), List.of())));

        assertEquals(1, result.hits().size());
        assertEquals("OCR", result.hits().getFirst().source());
    }

    @Test
    void platformSubtitleMaterialBindingProducesSubtitleSource() {
        DeepSeekUtils deepSeek = mock(DeepSeekUtils.class);
        EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
        QdrantVectorStore vectors = mock(QdrantVectorStore.class);
        VideoEvidenceRetrievalService service = service(deepSeek, embeddings, vectors);
        when(deepSeek.planRetrieval("二叉树")).thenReturn(new VideoRetrievalIntent(
                "二叉树", List.of("二叉树"), List.of()));
        when(embeddings.embed(anyString())).thenReturn(List.of(1.0, 0.0));
        when(vectors.enabled()).thenReturn(false);
        String fingerprint = "a".repeat(64);
        VideoContext.VideoSegment segment = new VideoContext.VideoSegment(
                0, 60_000, "二叉树", List.of(), List.of());
        VideoContext context = new VideoContext("fixture.mp4", "二叉树", List.of(segment),
                new VideoContext.MaterialBinding(fingerprint, "media:fixed-materials", "SUBTITLE", "CUE"));
        VideoChunk chunk = new VideoChunk(0, 300_000, "二叉树", List.of("二叉树"),
                List.of(segment), List.of(1.0, 0.0));

        EvidenceSearchResult result = service.searchDetailed(
                new RetrievalBinding(7L, fingerprint, "s5-v1", "generation-1"), 7L,
                "二叉树", context, List.of(chunk));

        assertEquals("PLATFORM_SUBTITLE", result.hits().getFirst().source());
        assertEquals("CUE", result.hits().getFirst().precision());
    }

    private Fixture bindingFixture(String transcript) {
        String fingerprint = "a".repeat(64);
        VideoContext.VideoSegment segment = new VideoContext.VideoSegment(
                0, 60_000, transcript, List.of(), List.of());
        VideoContext context = new VideoContext("fixture.mp4", transcript, List.of(segment),
                new VideoContext.MaterialBinding(fingerprint, "media:fixed-materials", "ASR", "FRAGMENT"));
        VideoChunk chunk = new VideoChunk(0, 300_000, transcript, List.of(transcript),
                List.of(segment), List.of(1.0, 0.0));
        return new Fixture(7L, new RetrievalBinding(7L, fingerprint, "s5-v1", "generation-1"),
                context, List.of(chunk));
    }

    private record Fixture(Long mediaId, RetrievalBinding binding, VideoContext context,
                           List<VideoChunk> chunks) { }

    private VideoChunk overviewChunk(long startMs, String text) {
        VideoContext.VideoSegment segment = new VideoContext.VideoSegment(
                startMs, startMs + 30_000, text, List.of(), List.of());
        return new VideoChunk(startMs, startMs + 300_000, "", List.of(), List.of(segment), List.of());
    }

    private VideoEvidenceRetrievalService service(DeepSeekUtils deepSeek,
                                                   EmbeddingUtils embeddings,
                                                   QdrantVectorStore vectors) {
        return new VideoEvidenceRetrievalService(deepSeek, embeddings, vectors,
                mock(AgentTelemetry.class), mock(MediaLifecycleService.class));
    }
}
