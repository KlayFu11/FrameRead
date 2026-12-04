package com.example.server.service;

import com.example.server.dto.*;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.AgentCheckpointMapper;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.utils.EmbeddingUtils;
import com.example.server.utils.MinioUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.LocalDateTime;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 真 MySQL/Qdrant 的发布、接管与退役；文档模型使用明确的计数替身。 */
@SpringJUnitConfig(MediaLifecycleMysqlIntegrationTest.Config.class)
@EnabledIfEnvironmentVariable(named = "S5_MYSQL_INTEGRATION", matches = "true")
class RetrievalSnapshotMysqlIntegrationTest {
    @Autowired MediaFileMapper media;
    @Autowired AgentCheckpointMapper checkpoints;
    @Autowired MediaLifecycleService lifecycle;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    final List<Long> fixtures = new ArrayList<>();
    final VideoChunkingService chunks = mock(VideoChunkingService.class);
    final EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
    final VideoContext context = new VideoContext("test://s5-source", "", List.of(
            new VideoContext.VideoSegment(1000, 9000, "数据库事务保证一致性", List.of(), List.of()),
            new VideoContext.VideoSegment(360000, 369000, "索引加快查询", List.of(), List.of())));

    Long fixture() throws Exception {
        MediaFile row = new MediaFile();
        row.setUserId(9000005L); row.setFilename("s5-retrieval-fixture.mp4");
        row.setStatus("COMPLETED"); row.setFilePath(context.source()); row.setUploadTime(LocalDateTime.now());
        assertEquals(1, media.insert(row)); fixtures.add(row.getId());
        checkpoints.upsert(row.getId(), "media:context", "CONTEXT_COMPLETED", json.writeValueAsString(context));
        return row.getId();
    }

    FixedMaterialStore materials() { return new FixedMaterialStore(media, checkpoints, lifecycle, mock(MinioUtils.class), json, transactions); }

    RetrievalSnapshotService service(QdrantVectorStore vectors) {
        when(embeddings.compatibilityKey()).thenReturn("fixture-embedding-v1");
        when(chunks.partition(anyList())).thenReturn(List.of(
                new VideoChunk(0, 300000, "", List.of(), List.of(context.segments().getFirst()), List.of()),
                new VideoChunk(300000, 600000, "", List.of(), List.of(context.segments().getLast()), List.of())));
        when(chunks.summarize(any())).thenAnswer(call -> summarized(call.getArgument(0)));
        when(chunks.vectorize(any())).thenAnswer(call -> {
            VideoChunk chunk = call.getArgument(0);
            return new VideoChunk(chunk.startTime(), chunk.endTime(), chunk.segmentSummary(), chunk.keywords(),
                    chunk.rawSegments(), List.of(1.0, 0.0, 0.0));
        });
        return new RetrievalSnapshotService(media, checkpoints, lifecycle, materials(), chunks, vectors, embeddings, json, transactions);
    }

    VideoChunk summarized(VideoChunk chunk) {
        return new VideoChunk(chunk.startTime(), chunk.endTime(), "已确认摘要", List.of("事务"), chunk.rawSegments(), chunk.embedding());
    }

    @AfterEach void removeOnlyOwnedFixtures() {
        for (Long id : fixtures) {
            jdbc.update("DELETE FROM agent_checkpoints WHERE media_id=?", id);
            jdbc.update("DELETE FROM media_files WHERE id=?", id);
        }
    }

    @Test void concurrentGoalsShareOneBuildAndRestartReadsPublishedSnapshot() throws Exception {
        Long id = fixture();
        var service = service(mock(QdrantVectorStore.class));
        var authority = materials();
        var one = authority.claimExecution(id, "one", AnalysisMode.GENERAL, authority.admit(id, "one", AnalysisMode.GENERAL));
        var two = authority.claimExecution(id, "two", AnalysisMode.REVIEW, authority.admit(id, "two", AnalysisMode.REVIEW));
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        doAnswer(call -> {
            entered.countDown(); assertTrue(release.await(10, TimeUnit.SECONDS));
            return summarized(call.getArgument(0));
        }).when(chunks).summarize(any());
        var first = CompletableFuture.supplyAsync(() -> service.prepare(id, context, one));
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            var busy = assertThrows(FixedMaterialStore.MaterialCoordinationException.class,
                    () -> service.prepare(id, context, two));
            assertEquals("RETRIEVAL_BUILD_BUSY", busy.getMessage());
        } finally { release.countDown(); }
        var published = first.get(15, TimeUnit.SECONDS);
        var restarted = new RetrievalSnapshotService(media, checkpoints, lifecycle, materials(), chunks,
                mock(QdrantVectorStore.class), embeddings, json, transactions);
        assertEquals(published.binding(), restarted.load(id, context).binding());
        verify(chunks, times(2)).summarize(any());
    }

    @Test void deletionDuringExternalWorkPreventsPublicationAndKeepsOtherMedia() throws Exception {
        Long id = fixture(), other = fixture();
        var service = service(mock(QdrantVectorStore.class));
        doAnswer(call -> {
            lifecycle.markDeleted(id, 9000005L, List.of(), () -> checkpoints.deleteByMediaId(id));
            return summarized(call.getArgument(0));
        }).when(chunks).summarize(any());
        assertThrows(java.util.NoSuchElementException.class, () -> service.repair(id));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM agent_checkpoints WHERE media_id=?", Integer.class, id));
        assertNotNull(media.selectById(other));
    }

    @Test void sameAdmissionRetryDoesNotResetPersistedModelCalls() throws Exception {
        Long id = fixture();
        var service = service(mock(QdrantVectorStore.class));
        ReflectionTestUtils.setField(service, "maxCalls", 1L);
        doAnswer(call -> {
            AgentExecutionBudget.recordCall("summary-fixture");
            AgentExecutionBudget.recordUsage("summary-fixture", 12, 0, true);
            return summarized(call.getArgument(0));
        }).when(chunks).summarize(any());
        var authority = materials();
        String admission = authority.admit(id, "budget", AnalysisMode.GENERAL);
        var first = authority.claimExecution(id, "budget", AnalysisMode.GENERAL, admission);
        try (var budget = service.executionBudget(first)) {
            assertThrows(AgentLoopService.BudgetExceededException.class, () -> service.prepare(id, context, first));
        }
        authority.releaseExecution(first);
        var retry = authority.claimExecution(id, "budget", AnalysisMode.GENERAL, admission);
        try (var budget = service.executionBudget(retry)) {
            assertThrows(AgentLoopService.BudgetExceededException.class, () -> service.prepare(id, context, retry));
        }
        assertNull(service.load(id, context));
        String ledger = jdbc.queryForObject("SELECT payload FROM agent_checkpoints WHERE media_id=? AND checkpoint_key LIKE 'media:retrieval:usage:%'", String.class, id);
        assertEquals(1, json.readTree(ledger).get("calls").asInt());
        assertEquals(12, json.readTree(ledger).get("tokens").asInt());
    }

    @Test void retryAfterBudgetConfigurationChangeKeepsAdmittedLimitAndLateUnknownUsage() throws Exception {
        Long id = fixture();
        var initialSettings = new AnalysisBudgetSettings(1, 50_000, 0, 600_000, 120_000, 2);
        var initial = new AnalysisWorkService(media, checkpoints, json, transactions, Clock.systemUTC(), initialSettings);
        var message = new AnalysisTaskMsg(id, AnalysisTaskMsg.START_ANALYSIS, null, "budget settings", "GENERAL");
        assertEquals(AnalysisWorkService.Admission.CREATED, initial.admit(message, () -> false, () -> { }));
        var first = initial.claim(message, () -> { });
        var service = service(mock(QdrantVectorStore.class));
        try (var budget = service.executionBudget(first)) {
            AgentExecutionBudget.recordCall("embedding");
            initial.release(first);
            AgentExecutionBudget.recordUnknown("embedding");
        }

        var changedSettings = new AnalysisBudgetSettings(8, 50_000, 0, 1_200_000, 240_000, 4);
        var restarted = new AnalysisWorkService(media, checkpoints, json, transactions, Clock.systemUTC(), changedSettings);
        var retry = restarted.claim(message, () -> { });
        assertEquals(initialSettings.current(), retry.policy());
        try (var budget = service.executionBudget(retry)) {
            assertThrows(AgentExecutionBudget.BudgetExceededException.class,
                    () -> AgentExecutionBudget.recordCall("embedding"));
        }

        String ledger = jdbc.queryForObject(
                "SELECT payload FROM agent_checkpoints WHERE media_id=? AND checkpoint_key LIKE 'media:retrieval:usage:%'",
                String.class, id);
        assertEquals(1, json.readTree(ledger).path("calls").asInt());
        assertEquals(1, json.readTree(ledger).path("unknown").asInt());
        assertEquals(0, json.readTree(ledger).path("pending").asInt());
    }

    @Test void liveRetirementDeletesOnlyOldGenerationInRealQdrant() throws Exception {
        Long id = fixture();
        String collection = "s5_test_" + UUID.randomUUID().toString().replace("-", "");
        String endpoint = System.getenv().getOrDefault("QDRANT_URL", "http://127.0.0.1:6333");
        String key = System.getenv().getOrDefault("QDRANT_API_KEY", "");
        QdrantVectorStore vectors = new QdrantVectorStore(true, endpoint, key, collection);
        try {
            var service = service(vectors);
            var old = service.repair(id);
            assertTrue(old.vectorReady());
            assertFalse(vectors.search(old.binding(), List.of(1.0, 0.0, 0.0), 5).isEmpty());
            vectors.deleteGeneration(old.binding());
            assertFalse(vectors.containsAll(old.binding(), old.chunks()));
            var recovered = service.repair(id);
            assertTrue(recovered.vectorReady());
            assertTrue(vectors.containsAll(recovered.binding(), recovered.chunks()));
            verify(chunks, times(2)).summarize(any());
            verify(chunks, times(2)).vectorize(any());
            when(embeddings.compatibilityKey()).thenReturn("fixture-embedding-v2");
            var current = service.repair(id);
            assertTrue(current.vectorReady());
            assertNotEquals(old.binding().generation(), current.binding().generation());
            var cleanup = new MediaCleanupService(media, lifecycle, transactions,
                    List.of(new VectorGenerationCleanupHandler(vectors, json)), 5, 1000);
            cleanup.cleanupNow(id);
            assertTrue(vectors.search(old.binding(), List.of(1.0, 0.0, 0.0), 5).isEmpty());
            assertFalse(vectors.search(current.binding(), List.of(1.0, 0.0, 0.0), 5).isEmpty());
            lifecycle.markDeleted(id, 9000005L, List.of(), () -> checkpoints.deleteByMediaId(id));
            cleanup.cleanupNow(id);
            assertTrue(vectors.search(current.binding(), List.of(1.0, 0.0, 0.0), 5).isEmpty());
            assertEquals("DONE", media.selectTombstone(id).getCleanupStatus());
        } finally {
            var http = new okhttp3.OkHttpClient.Builder().callTimeout(java.time.Duration.ofSeconds(10)).build();
            var request = new okhttp3.Request.Builder().url(endpoint + "/collections/" + collection).delete();
            if (!key.isBlank()) request.header("api-key", key);
            try (var response = http.newCall(request.build()).execute()) {
                assertTrue(response.isSuccessful() || response.code() == 404);
            } finally { http.connectionPool().evictAll(); http.dispatcher().executorService().shutdown(); }
        }
    }
}
