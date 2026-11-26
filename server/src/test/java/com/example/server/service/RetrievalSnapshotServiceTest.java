package com.example.server.service;

import com.example.server.dto.FixedMediaMaterials;
import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.AgentCheckpointMapper;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.utils.EmbeddingUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RetrievalSnapshotServiceTest {
    final MediaFileMapper media = mock(MediaFileMapper.class);
    final AgentCheckpointMapper checkpoints = mock(AgentCheckpointMapper.class);
    final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    final ObjectMapper json = new ObjectMapper();
    final MediaLifecycleService lifecycle = spy(new MediaLifecycleService(media, transactions, json));
    final FixedMaterialStore materials = mock(FixedMaterialStore.class);
    final AgentCheckpointService contexts = mock(AgentCheckpointService.class);
    final VideoChunkingService chunking = mock(VideoChunkingService.class);
    final QdrantVectorStore vectors = mock(QdrantVectorStore.class);
    final EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
    final Map<String, String> records = new HashMap<>();
    final MediaFile row = new MediaFile();
    final VideoContext context = new VideoContext("test://saved", "", List.of(
            new VideoContext.VideoSegment(1000, 8000, "数据库使用事务保证一致性", List.of(), List.of())));

    RetrievalSnapshotServiceTest() {
        row.setId(42L);
        row.setSourceType("LOCAL");
        when(media.lockById(42L)).thenReturn(row);
        when(media.selectById(42L)).thenReturn(row);
        doReturn(row).when(lifecycle).lockActive(42L);
        when(media.saveLifecycle(any(), anyLong())).thenReturn(1);
        when(checkpoints.findPayload(eq(42L), anyString())).thenAnswer(c -> records.get(c.getArgument(1)));
        doAnswer(c -> { records.put(c.getArgument(1), c.getArgument(3)); return null; })
                .when(checkpoints).upsert(eq(42L), anyString(), anyString(), anyString());
        try { records.put("media:context", json.writeValueAsString(context)); }
        catch (Exception error) { throw new IllegalStateException(error); }
        when(embeddings.compatibilityKey()).thenReturn("test-embedding-v1");
        when(chunking.partition(anyList())).thenReturn(List.of(new VideoChunk(1000, 8000,
                "", List.of(), context.segments(), List.of())));
        when(chunking.summarize(any())).thenAnswer(c -> new VideoChunk(1000, 8000,
                "事务保证一致性", List.of("事务"), context.segments(), List.of()));
        when(chunking.vectorize(any())).thenAnswer(c -> c.getArgument(0));
    }

    RetrievalSnapshotService service() {
        return new RetrievalSnapshotService(media, checkpoints, lifecycle, materials,
                chunking, vectors, embeddings, json, transactions);
    }

    @Test
    void explicitLegacyRepairPublishesLocalEvidenceEvenWithoutVectorInfrastructure() {
        var snapshot = service().repair(42L);
        assertNotNull(snapshot, "可用历史context必须能构建仅本媒体的检索快照");
        assertFalse(snapshot.vectorReady());
        assertEquals(42L, snapshot.binding().mediaId());
        assertTrue(snapshot.binding().fingerprint().startsWith("legacy:"));
        assertEquals("数据库使用事务保证一致性", snapshot.chunks().getFirst().rawSegments().getFirst().transcript());
        assertNotNull(service().load(42L, context), "新服务实例能从持久快照读取");
    }

    @Test
    void readingMissingOrObsoleteSnapshotNeverBuildsOrIndexesDocuments() {
        assertNull(service().load(42L, context));
        verifyNoInteractions(chunking, vectors, materials);
        verify(embeddings, never()).embed(anyString());
        service().repair(42L);
        clearInvocations(chunking, vectors, materials);
        when(embeddings.compatibilityKey()).thenReturn("incompatible-model");
        assertNull(service().load(42L, context));
        verifyNoInteractions(chunking, vectors, materials);
    }

    @Test
    void anUnadmittedCallerCannotPublishAndWrongInputCannotReadExistingEvidence() {
        assertThrows(SecurityException.class, () -> service().prepare(42L, context, null));
        assertFalse(records.containsKey(RetrievalSnapshotService.PUBLISHED));
        service().repair(42L);
        VideoContext other = new VideoContext("test://other", "", List.of(
                new VideoContext.VideoSegment(1000, 8000, "另一来源", List.of(), List.of())));
        assertNull(service().load(42L, other));
    }

    @Test
    void unknownVectorWriteKeepsLocalSnapshotAndDurableUnsettledCleanupObligation() {
        when(vectors.enabled()).thenReturn(true);
        when(chunking.vectorize(any())).thenAnswer(c -> {
            VideoChunk chunk = c.getArgument(0);
            return new VideoChunk(chunk.startTime(), chunk.endTime(), chunk.segmentSummary(),
                    chunk.keywords(), chunk.rawSegments(), List.of(1.0, 0.0));
        });
        doThrow(new IllegalStateException("injected timeout")).when(vectors).upsert(any(com.example.server.dto.RetrievalBinding.class), anyList());
        var snapshot = service().repair(42L);
        assertFalse(snapshot.vectorReady());
        assertEquals("VECTOR_WRITE_UNCONFIRMED", snapshot.vectorStatus());
        assertNotNull(service().load(42L, context));
        var item = lifecycle.manifest(row).items.getFirst();
        assertFalse(item.settled);
        assertFalse(item.done);
        assertEquals("ABANDONED", item.candidateState);
    }

    @Test
    void successfulVectorRepairReusesConfirmedSummaryAndPublishesOnlyOneGeneration() {
        when(vectors.enabled()).thenReturn(true);
        when(vectors.containsAll(any(), anyList())).thenReturn(true);
        when(chunking.vectorize(any())).thenAnswer(c -> {
            VideoChunk chunk = c.getArgument(0);
            return new VideoChunk(chunk.startTime(), chunk.endTime(), chunk.segmentSummary(),
                    chunk.keywords(), chunk.rawSegments(), List.of(1.0, 0.0));
        });
        var first = service().repair(42L);
        assertTrue(first.vectorReady());
        var second = service().repair(42L);
        assertEquals(first.binding(), second.binding());
        verify(chunking, times(1)).summarize(any());
        verify(vectors, times(1)).upsert(eq(first.binding()), anyList());
        assertEquals("ADOPTED", lifecycle.manifest(row).items.getFirst().candidateState);
    }

    @Test
    void disabledInfrastructureReportsCurrentUnavailabilityWithoutErasingPublishedGeneration() {
        when(vectors.enabled()).thenReturn(true);
        when(chunking.vectorize(any())).thenAnswer(call -> {
            VideoChunk chunk = call.getArgument(0);
            return new VideoChunk(chunk.startTime(), chunk.endTime(), chunk.segmentSummary(), chunk.keywords(),
                    chunk.rawSegments(), List.of(1.0, 0.0));
        });
        var published = service().repair(42L);
        assertTrue(published.vectorReady());
        clearInvocations(chunking, vectors);
        when(vectors.enabled()).thenReturn(false);
        var disabled = service().repair(42L);
        assertEquals(published.binding(), disabled.binding());
        assertFalse(disabled.vectorReady());
        assertEquals("VECTOR_DISABLED", disabled.vectorStatus());
        assertTrue(service().load(42L, context).vectorReady(), "设施开关不抹除已发布代次的历史事实");
        verifyNoInteractions(chunking);
        verify(vectors, never()).containsAll(any(), anyList());
        verify(vectors, never()).upsert(any(com.example.server.dto.RetrievalBinding.class), anyList());
    }

    @Test
    void textlessFrameChunkDoesNotBlockIndexingOfTextChunks() throws Exception {
        when(vectors.enabled()).thenReturn(true);
        VideoContext.VideoSegment textSegment = new VideoContext.VideoSegment(
                0, 1_000, "数据库事务", List.of(), List.of());
        VideoContext.VideoSegment frameSegment = new VideoContext.VideoSegment(
                310_000, 310_000, "", List.of(), List.of("media/42/evidence-frames/frame.jpg"));
        VideoContext twoSegments = new VideoContext("test://saved", "", List.of(textSegment, frameSegment));
        records.put("media:context", json.writeValueAsString(twoSegments));
        List<VideoChunk> chunks = List.of(
                new VideoChunk(0, 300_000, "", List.of(), List.of(textSegment), List.of()),
                new VideoChunk(300_000, 600_000, "", List.of(), List.of(frameSegment), List.of()));
        when(chunking.partition(anyList())).thenReturn(chunks);
        when(chunking.summarize(any())).thenAnswer(call -> {
            VideoChunk chunk = call.getArgument(0);
            boolean hasText = chunk.startTime() == 0;
            return new VideoChunk(chunk.startTime(), chunk.endTime(), hasText ? "事务" : "",
                    hasText ? List.of("事务") : List.of(), chunk.rawSegments(), List.of());
        });
        when(chunking.vectorize(any())).thenAnswer(call -> {
            VideoChunk chunk = call.getArgument(0);
            return new VideoChunk(chunk.startTime(), chunk.endTime(), chunk.segmentSummary(), chunk.keywords(),
                    chunk.rawSegments(), chunk.keywords().isEmpty() ? List.of() : List.of(1.0, 0.0));
        });

        var snapshot = service().repair(42L);

        assertTrue(snapshot.vectorReady());
        assertEquals(2, snapshot.chunks().size());
        verify(vectors).upsert(eq(snapshot.binding()), argThat(value -> value.size() == 1));
    }

    @Test
    void vectorLookupFailureKeepsPublishedGenerationWithoutRebuildingOrRetiring() {
        when(vectors.enabled()).thenReturn(true);
        when(chunking.vectorize(any())).thenAnswer(c -> {
            VideoChunk chunk = c.getArgument(0);
            return new VideoChunk(chunk.startTime(), chunk.endTime(), chunk.segmentSummary(), chunk.keywords(),
                    chunk.rawSegments(), List.of(1.0, 0.0));
        });
        var published = service().repair(42L);
        assertTrue(published.vectorReady());
        clearInvocations(chunking, vectors);
        when(vectors.containsAll(any(), anyList())).thenThrow(new IllegalStateException("injected qdrant outage"));

        var degraded = service().repair(42L);

        assertEquals(published.binding(), degraded.binding());
        assertFalse(degraded.vectorReady());
        assertEquals("VECTOR_UNAVAILABLE", degraded.vectorStatus());
        assertTrue(service().load(42L, context).vectorReady(), "设施不可用不改变已发布事实");
        verifyNoInteractions(chunking);
        verify(vectors, never()).upsert(any(com.example.server.dto.RetrievalBinding.class), anyList());
    }

    @Test
    void explicitRepairRecoversMissingVectorPointsWithoutRegeneratingConfirmedModelWork() {
        when(vectors.enabled()).thenReturn(true);
        when(vectors.containsAll(any(), anyList())).thenReturn(false);
        when(chunking.vectorize(any())).thenAnswer(c -> {
            VideoChunk chunk = c.getArgument(0);
            return new VideoChunk(chunk.startTime(), chunk.endTime(), chunk.segmentSummary(), chunk.keywords(),
                    chunk.rawSegments(), List.of(1.0, 0.0));
        });
        var original = service().repair(42L);
        var recovered = service().repair(42L);
        assertTrue(recovered.vectorReady());
        assertNotEquals(original.binding().generation(), recovered.binding().generation());
        verify(chunking, times(1)).summarize(any());
        verify(chunking, times(1)).vectorize(any());
        assertEquals("RETIRED", lifecycle.manifest(row).items.getFirst().candidateState);
    }

    @Test
    void lostLocalCommitReplyIsResolvedFromDurablePublishedSnapshot() {
        var replied = new java.util.concurrent.atomic.AtomicBoolean();
        doAnswer(call -> {
            if (records.containsKey(RetrievalSnapshotService.PUBLISHED) && replied.compareAndSet(false, true))
                throw new IllegalStateException("reply lost after commit");
            return null;
        }).when(transactions).commit(any());
        var snapshot = service().repair(42L);
        assertNotNull(snapshot);
        assertEquals(snapshot.binding(), service().load(42L, context).binding());
        verify(chunking, times(1)).summarize(any());
    }

    @Test
    void validJsonButCorruptedRecoveryProgressCannotBePublishedUnderTheOriginalFingerprint() {
        service().repair(42L);
        records.remove(RetrievalSnapshotService.PUBLISHED);
        records.put(RetrievalSnapshotService.BUILD, records.get(RetrievalSnapshotService.BUILD)
                .replace("数据库使用事务保证一致性", "另一媒体的文本"));
        var restored = service().repair(42L);
        assertEquals(context.segments(), restored.chunks().getFirst().rawSegments());
        verify(chunking, times(2)).summarize(any());
        assertNotNull(service().load(42L, context));
    }

    @Test
    void unavailableUsageLedgerStopsBeforeSendingAnotherModelRequest() {
        var sent = new java.util.concurrent.atomic.AtomicInteger();
        doThrow(new IllegalStateException("injected ledger outage")).when(checkpoints)
                .upsert(eq(42L), startsWith("media:retrieval:usage:"), anyString(), anyString());
        when(chunking.summarize(any())).thenAnswer(call -> {
            AgentExecutionBudget.recordCall("summary");
            sent.incrementAndGet();
            return call.getArgument(0);
        });
        assertThrows(FixedMaterialStore.MaterialCoordinationException.class, () -> service().repair(42L));
        assertEquals(0, sent.get());
        assertFalse(records.containsKey(RetrievalSnapshotService.PUBLISHED));
    }

    @Test
    void confirmedDerivationFromSameFingerprintAndVersionIsReusedWithTargetEvidence() throws Exception {
        var reuse = prepareReuseSource("MODEL");
        var reused = reuse.service.reuseChunks(42L, context);

        assertEquals(1, reused.size());
        assertEquals("事务保证一致性", reused.getFirst().segmentSummary());
        assertEquals(List.of("事务"), reused.getFirst().keywords());
        assertEquals(List.of(0.1, 0.2), reused.getFirst().embedding());
        assertEquals(context.segments(), reused.getFirst().rawSegments());
    }

    @Test
    void legacySnapshotWithoutSummarySourceIsRecomputedInsteadOfAdopted() throws Exception {
        var source = prepareReuseSource(null);
        var reused = source.service.reuseChunks(42L, context);

        assertEquals(1, reused.size());
        assertEquals("", reused.getFirst().segmentSummary());
        assertEquals(List.of(), reused.getFirst().keywords());
        assertEquals(List.of(), reused.getFirst().embedding());
        assertEquals(context.segments(), reused.getFirst().rawSegments());
    }

    @Test
    void emptyOrUnknownSummarySourceIsRecomputedInsteadOfAdopted() throws Exception {
        for (String sourceKind : List.of("EMPTY", "UNKNOWN")) {
            var source = prepareReuseSource(sourceKind);
            var reused = source.service.reuseChunks(42L, context);

            assertEquals(1, reused.size());
            assertEquals("", reused.getFirst().segmentSummary());
            assertEquals(List.of(), reused.getFirst().keywords());
            assertEquals(List.of(), reused.getFirst().embedding());
            assertEquals(context.segments(), reused.getFirst().rawSegments());
        }
    }

    @Test
    void incompatibleVersionOrOtherOwnerFallsBackToLocalPartition() throws Exception {
        var source = prepareReuseSource("MODEL");
        records.clear();
        source.publish(source.service.version() + "-other");
        assertTrue(source.service.reuseChunks(42L, context).isEmpty());

        when(media.selectById(99L)).thenAnswer(call -> sourceRow(2L, false));
        assertTrue(source.service.reuseChunks(42L, context).isEmpty());
    }

    private final class ReuseFixture {
        final RetrievalSnapshotService service;
        final MediaFile source;

        ReuseFixture(RetrievalSnapshotService service, MediaFile source) {
            this.service = service;
            this.source = source;
        }

        void publish(String version) throws Exception {
            publish(version, "MODEL");
        }

        void publish(String version, String summarySource) throws Exception {
            var binding = new com.example.server.dto.RetrievalBinding(99L, "fp", version, "gen-1");
            var chunk = new VideoChunk(1000, 8000, "事务保证一致性", List.of("事务"),
                    context.segments(), List.of(0.1, 0.2), summarySource);
            var snapshot = new com.example.server.dto.RetrievalSnapshot(binding, List.of(chunk), true, "VECTOR_READY");
            String snapshotJson = json.writeValueAsString(snapshot);
            String payload = "{\"snapshot\":" + snapshotJson + ",\"checksum\":\""
                    + FixedMaterialFingerprint.sha256(snapshotJson.getBytes(java.nio.charset.StandardCharsets.UTF_8)) + "\"}";
            when(checkpoints.findPayload(eq(99L), eq(RetrievalSnapshotService.PUBLISHED))).thenReturn(payload);
        }
    }

    private MediaFile sourceRow(Long userId, boolean deleted) {
        MediaFile source = new MediaFile();
        source.setId(99L); source.setUserId(userId); source.setDeleted(deleted);
        source.setSourceType("LOCAL");
        source.setSourceSha256("a".repeat(64));
        source.setFixedMaterialsFingerprint("fp");
        return source;
    }

    private FixedMediaMaterials material(String sourceSha) {
        var text = new FixedMediaMaterials.TextMaterial("ASR", null, null, "FRAGMENT", null, null,
                List.of(new FixedMediaMaterials.TextObservation(1000, 8000, "数据库使用事务保证一致性",
                        "数据库使用事务保证一致性", "FRAGMENT", "VALID")), List.of());
        return new FixedMediaMaterials("s4-v2", "f".repeat(64), "text-v1", "context-v1", text, List.of(),
                FixedMaterialContext.compose("test://saved", text, List.of()),
                new FixedMediaMaterials.InputIdentity(sourceSha, "LOCAL", null, null, null));
    }

    private ReuseFixture prepareReuseSource(String summarySource) throws Exception {
        row.setUserId(1L); row.setSourceSha256("a".repeat(64));
        when(media.selectById(99L)).thenAnswer(call -> sourceRow(1L, false));
        when(materials.read(42L)).thenReturn(material("a".repeat(64)));
        when(materials.read(99L)).thenReturn(material("a".repeat(64)));
        var reuse = mock(ReuseCandidateService.class);
        when(reuse.materialCandidates(1L, "a".repeat(64), 42L)).thenReturn(List.of(99L));
        var service = service();
        service.setReuseCandidateService(reuse);
        var fixture = new ReuseFixture(service, sourceRow(1L, false));
        if (summarySource == null) {
            var binding = new com.example.server.dto.RetrievalBinding(99L, "fp", service.version(), "gen-1");
            var chunk = new VideoChunk(1000, 8000, "事务保证一致性", List.of("事务"),
                    context.segments(), List.of(0.1, 0.2));
            var snapshot = new com.example.server.dto.RetrievalSnapshot(binding, List.of(chunk), true, "VECTOR_READY");
            String snapshotJson = json.writeValueAsString(snapshot);
            String payload = "{\"snapshot\":" + snapshotJson + ",\"checksum\":\""
                    + FixedMaterialFingerprint.sha256(snapshotJson.getBytes(java.nio.charset.StandardCharsets.UTF_8)) + "\"}";
            when(checkpoints.findPayload(eq(99L), eq(RetrievalSnapshotService.PUBLISHED))).thenReturn(payload);
        } else if ("EMPTY".equals(summarySource) || "UNKNOWN".equals(summarySource)) {
            fixture.publish(service.version(), summarySource);
        } else {
            fixture.publish(service.version());
        }
        return fixture;
    }
}
