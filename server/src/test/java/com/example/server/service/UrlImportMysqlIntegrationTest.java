package com.example.server.service;

import com.example.server.config.UrlImportProperties;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.MediaFileMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.PlatformTransactionManager;
import com.example.server.common.ErrorCode;
import com.example.server.exception.BusinessException;
import com.example.server.service.source.SourceService;
import com.example.server.service.source.SourceExecutor;
import com.example.server.service.source.SourceHttp;
import com.example.server.config.SourceProperties;
import com.example.server.mapper.AgentCheckpointMapper;
import com.example.server.utils.MinioUtils;
import io.minio.MinioClient;
import io.minio.GetObjectArgs;
import io.minio.RemoveObjectArgs;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;

import java.util.ArrayList;
import java.util.List;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringJUnitConfig(UrlImportMysqlIntegrationTest.Config.class)
@EnabledIfEnvironmentVariable(named = "S3_MYSQL_INTEGRATION", matches = "true")
class UrlImportMysqlIntegrationTest {
    @Autowired UrlImportStore store;
    @Autowired JdbcTemplate jdbc;
    @Autowired MediaLifecycleService lifecycle;
    @Autowired UrlImportProperties properties;
    @Autowired MediaFileMapper mediaMapper;
    @Autowired ObjectMapper json;
    @Autowired PlatformTransactionManager transactions;
    @TempDir Path temporary;
    private final List<String> fixtures = new ArrayList<>();

    @AfterEach void removeOwnFixtures() {
        for (String id : fixtures) {
            Long bound = store.read(id).mediaId;
            if (bound != null) jdbc.update("DELETE FROM media_files WHERE id=?", bound);
            jdbc.update("DELETE FROM url_import_preparations WHERE id=?", id);
        }
    }

    @Test void sourceAndBytesArePublishedOnceAndBindingSurvivesLostConfirmation() {
        UrlImportStore.Preparation operation = store.begin(9000031L);
        fixtures.add(operation.id);
        store.fetchStopped(operation.id);
        store.objectStarted(operation.id);
        store.objectSettled(operation.id);
        MediaFile candidate = new MediaFile();
        candidate.setFilename("selected.mp4");
        candidate.setFilePath("http://fixture/media/" + operation.objectKey);
        candidate.setSourceType("YOUTUBE");
        candidate.setSourceIdentity("{\"videoId\":\"abcdefghijk\"}");
        candidate.setSourceSha256("a".repeat(64));
        candidate.setContentHash("b".repeat(32));
        MediaFile published = store.publish(operation.id, candidate);
        assertNotNull(published.getId());
        assertEquals(published.getId(), store.read(operation.id).mediaId);
        assertEquals("PUBLISHED", store.read(operation.id).state);
        MediaFile owned = lifecycle.requireOwned(published.getId(), 9000031L);
        assertEquals("YOUTUBE", owned.getSourceType());
        assertEquals("a".repeat(64), owned.getSourceSha256());
        assertEquals("{\"videoId\":\"abcdefghijk\"}", owned.getSourceIdentity());
        assertThrows(IllegalStateException.class, () -> store.publish(operation.id, candidate));
        assertThrows(SecurityException.class, () -> lifecycle.requireOwned(published.getId(), 9000032L));
    }

    @Test void concurrentUserAndPhysicalHostSlotsRemainHeldUntilExecutionSettles() {
        var first = begin(9000031L);
        BusinessException sameUser = assertThrows(BusinessException.class, () -> store.begin(9000031L));
        assertEquals(ErrorCode.RATE_LIMITED, sameUser.errorCode());
        var second = begin(9000032L);
        BusinessException hostFull = assertThrows(BusinessException.class, () -> store.begin(9000033L));
        assertEquals(ErrorCode.RATE_LIMITED, hostFull.errorCode());
        store.objectStarted(first.id);
        store.objectUnknown(first.id);
        store.close(first.id);
        assertThrows(BusinessException.class, () -> store.begin(9000031L));
        store.objectSettled(first.id);
        var replacement = begin(9000031L);
        store.close(replacement.id);
        store.close(second.id);
    }

    @Test void unknownWriteCannotBeDeletedOrDeclaredDoneAndBudgetSurvivesNewWorker() throws Exception {
        var operation = begin(9000031L);
        store.objectStarted(operation.id);
        store.objectUnknown(operation.id);
        store.close(operation.id);
        var objects = mock(UrlImportObjectStore.class);
        var source = mock(SourceService.class);
        for (int attempt = 0; attempt < 5; attempt++) {
            store.locked(operation.id, row -> { row.ledger.objectNext = 0; return null; });
            new UrlImportCleanupService(store, objects, source, properties).cleanupNow(operation.id);
        }
        var exhausted = store.read(operation.id);
        assertEquals("EXHAUSTED", exhausted.cleanupStatus);
        assertEquals(5, exhausted.ledger.objectAttempts);
        assertFalse(exhausted.ledger.objectDone);
        verify(objects, never()).remove(anyString());
        assertThrows(BusinessException.class, () -> store.begin(9000031L));
        store.objectSettled(operation.id);
        assertEquals("EXHAUSTED", store.read(operation.id).cleanupStatus);
        assertEquals(1, store.retryExhausted(operation.id));
        new UrlImportCleanupService(store, objects, source, properties).cleanupNow(operation.id);
        assertEquals("DONE", store.read(operation.id).cleanupStatus);
        verify(objects).remove(operation.objectKey);
        assertEquals("CLOSED", store.read(operation.id).state);
    }

    @Test void latePublicationCannotWinAfterCleanupClosesEligibility() {
        var operation = begin(9000031L);
        store.objectStarted(operation.id);
        store.objectSettled(operation.id);
        store.close(operation.id);
        assertThrows(IllegalStateException.class, () -> store.publish(operation.id, new MediaFile()));
        assertNull(store.read(operation.id).mediaId);
    }

    @Test void publicationThatOutlivesTheRemainingBudgetRollsBackItsMediaAndBinding() {
        var operation = begin(9000031L);
        store.objectStarted(operation.id);
        store.objectSettled(operation.id);
        jdbc.update("UPDATE url_import_preparations SET deadline=? WHERE id=?",
                System.currentTimeMillis() + 1500, operation.id);
        MediaFileMapper delayed = spy(mediaMapper);
        doAnswer(call -> {
            Object inserted = call.callRealMethod();
            Thread.sleep(1600);
            return inserted;
        }).when(delayed).insert(any(MediaFile.class));
        var bounded = new UrlImportStore(jdbc, transactions, json, delayed, properties);
        MediaFile candidate = new MediaFile();
        candidate.setFilename("deadline.mp4");
        candidate.setFilePath("http://fixture/media/" + operation.objectKey);
        candidate.setSourceType("YOUTUBE");
        candidate.setSourceIdentity("{\"videoId\":\"abcdefghijk\"}");
        candidate.setSourceSha256("a".repeat(64));
        assertThrows(RuntimeException.class, () -> bounded.publish(operation.id, candidate));
        assertNull(store.read(operation.id).mediaId);
        assertEquals("PREPARING", store.read(operation.id).state);
        if (candidate.getId() != null) assertThrows(java.util.NoSuchElementException.class,
                () -> lifecycle.requireOwned(candidate.getId(), 9000031L));
    }

    @Test void realObjectAndDatabasePublishActualBytesAndRecoveredBindingNeverResurrectsDeletedMedia() throws Exception {
        String endpoint = System.getenv().getOrDefault("MINIO_ENDPOINT", "http://127.0.0.1:9000");
        String bucket = System.getenv().getOrDefault("MINIO_BUCKET", "media");
        MinioClient client = MinioClient.builder().endpoint(endpoint)
                .credentials(System.getenv("MINIO_ACCESS_KEY"), System.getenv("MINIO_SECRET_KEY")).build();
        properties.setDirectory(temporary.toString());
        var executor = mock(SourceExecutor.class);
        var metadata = json.readTree("{\"id\":\"single-fixture\",\"title\":\"source fixture\",\"duration\":0.12}");
        when(executor.inspect(anyString(), any(), any())).thenReturn(metadata);
        when(executor.executionSettled(any())).thenReturn(true);
        when(executor.download(anyString(), any(), any())).thenAnswer(call -> {
            Path file = call.getArgument(1, Path.class).resolve("video.mp4");
            Files.write(file, new byte[]{1, 2, 3, 4, 5});
            return new SourceExecutor.ToolDownload(file, metadata);
        });
        var source = new SourceService(new SourceProperties(), mock(SourceHttp.class), executor);
        var media = new MediaService(mediaMapper, mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS),
                new MinioUtils(client, client, bucket, endpoint), json, lifecycle, mock(MediaCleanupService.class),
                mock(AgentCheckpointMapper.class), mock(TaskEventService.class));
        try (var objects = new UrlImportObjectStore(client, client, bucket, endpoint)) {
            var cleanup = new UrlImportCleanupService(store, objects, source, properties);
            var uncertainStore = spy(store);
            var deleteBeforeConfirmation = new AtomicBoolean(false);
            doAnswer(call -> {
                MediaFile saved = (MediaFile) call.callRealMethod();
                if (deleteBeforeConfirmation.get()) lifecycle.markDeleted(saved.getId(), 9000031L, List.of(), () -> {});
                throw new IllegalStateException("injected lost commit confirmation");
            }).when(uncertainStore).publish(anyString(), any());
            var ingest = new UrlImportService(source, uncertainStore, objects, cleanup, media, properties, json);
            MediaFile saved = ingest.ingest("https://example.com/video?signature=private-fixture", 9000031L);
            assertEquals("GENERIC", saved.getSourceType());
            assertEquals("74f81fe167d99b4cb41d6d0ccda82278caee9f3e2f25d5e5a3936ff3dcec60d0", saved.getSourceSha256());
            assertFalse(saved.getSourceIdentity().contains("signature"));
            String key = saved.getFilePath().substring((endpoint + "/" + bucket + "/").length());
            try (var body = client.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build())) {
                assertArrayEquals(new byte[]{1, 2, 3, 4, 5}, body.readAllBytes());
            }
            deleteBeforeConfirmation.set(true);
            assertThrows(java.util.NoSuchElementException.class, () -> ingest.ingest("https://example.com/second", 9000031L));
            for (String id : jdbc.queryForList("SELECT id FROM url_import_preparations WHERE user_id=?", String.class, 9000031L)) {
                if (!fixtures.contains(id)) fixtures.add(id);
                var row = store.read(id);
                assertEquals("PUBLISHED", row.state);
                assertEquals("DONE", row.cleanupStatus);
                client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(row.objectKey).build());
            }
            verify(executor, times(2)).download(anyString(), any(), any(Instant.class));
        } finally {
            for (String id : jdbc.queryForList("SELECT id FROM url_import_preparations WHERE user_id=?", String.class, 9000031L))
                if (!fixtures.contains(id)) fixtures.add(id);
        }
    }

    private UrlImportStore.Preparation begin(Long user) {
        var operation = store.begin(user);
        fixtures.add(operation.id);
        return operation;
    }

    @Configuration
    @Import(MediaLifecycleMysqlIntegrationTest.Config.class)
    static class Config {
        @Bean UrlImportProperties importProperties() { return new UrlImportProperties(); }
        @Bean UrlImportStore imports(JdbcTemplate jdbc, PlatformTransactionManager manager,
                                    ObjectMapper json, MediaFileMapper media, UrlImportProperties properties) {
            return new UrlImportStore(jdbc, manager, json, media, properties);
        }
    }
}
