package com.example.server.service;

import com.example.server.config.UploadProperties;
import com.example.server.common.ErrorCode;
import com.example.server.entity.MediaFile;
import com.example.server.exception.BusinessException;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.mapper.AgentCheckpointMapper;
import com.example.server.utils.MinioUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.PlatformTransactionManager;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.Callable;
import java.io.IOException;
import java.util.NoSuchElementException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringJUnitConfig(UploadSessionMysqlIntegrationTest.Config.class)
@EnabledIfEnvironmentVariable(named = "S2_MYSQL_INTEGRATION", matches = "true")
class UploadSessionMysqlIntegrationTest {
    @Autowired UploadSessionStore store;
    @Autowired UploadObjectStore objects;
    @Autowired MediaService mediaService;
    @Autowired UploadProperties properties;
    @Autowired JdbcTemplate jdbc;
    @Autowired MediaFileMapper mediaMapper;
    @Autowired MediaLifecycleService lifecycle;
    private final List<String> fixtures = new ArrayList<>();
    private final Map<String, byte[]> bytes = new ConcurrentHashMap<>();
    private ChunkUploadService service;

    @BeforeEach
    void setup() throws Exception {
        reset(objects);
        when(objects.put(anyString(), any(InputStream.class), anyLong(), anyBoolean())).thenAnswer(call -> {
            bytes.put(call.getArgument(0), call.getArgument(1, InputStream.class).readAllBytes());
            return "http://test/media/" + call.getArgument(0);
        });
        doAnswer(call -> {
            byte[] content = bytes.get(call.getArgument(0));
            if (content == null) throw new IllegalStateException("missing fixture object");
            call.getArgument(1, OutputStream.class).write(content);
            return null;
        }).when(objects).copyTo(anyString(), any(OutputStream.class));
        doAnswer(call -> { bytes.remove(call.getArgument(0)); return null; }).when(objects).remove(anyString());
        when(objects.url(anyString())).thenAnswer(call -> "http://test/media/" + call.getArgument(0));
        service = new ChunkUploadService(store, objects, mediaService, properties);
    }

    @AfterEach
    void removeOnlyOwnFixtures() throws Exception {
        for (String id : fixtures) {
            jdbc.update("DELETE FROM media_files WHERE upload_id=?", id);
            jdbc.update("DELETE FROM upload_sessions WHERE upload_id=?", id);
        }
        service.close();
    }

    @Test
    void confirmedChunksAndCompletionSurviveANewServiceWithoutRedis() throws Exception {
        String id = initialize(2);
        service.uploadChunk(id, 0, 2, chunk(1, 2, 3), 9000021L);
        assertEquals(Set.of(0), service.uploadedChunks(id, 9000021L));
        assertThrows(BusinessException.class, () -> service.complete(id, 9000021L));
        service.close();
        service = new ChunkUploadService(store, objects, mediaService, properties);
        service.uploadChunk(id, 1, 2, chunk(4, 5), 9000021L);
        MediaFile first = service.complete(id, 9000021L);
        assertEquals("LOCAL", first.getSourceType());
        assertEquals("74f81fe167d99b4cb41d6d0ccda82278caee9f3e2f25d5e5a3936ff3dcec60d0", first.getSourceSha256());
        assertEquals(first.getId(), service.complete(id, 9000021L).getId());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM media_files WHERE upload_id=?", Integer.class, id));
        assertArrayEquals(new byte[]{1, 2, 3, 4, 5}, bytes.get(first.getFilePath().substring("http://test/media/".length())));
    }

    @Test
    void firstConfirmedBytesAreImmutableAndPollingOrRepeatingDoesNotRenewIdle() throws Exception {
        String id = initialize(1);
        service.uploadChunk(id, 0, 1, chunk(1, 2), 9000021L);
        long expiry = store.read(id, 9000021L).expiresAt;
        service.status(id, 9000021L);
        service.uploadChunk(id, 0, 1, chunk(1, 2), 9000021L);
        assertEquals(expiry, store.read(id, 9000021L).expiresAt);
        assertCode(ErrorCode.UPLOAD_CHUNK_CONFLICT, () -> service.uploadChunk(id, 0, 1, chunk(1, 3), 9000021L));
        verify(objects, times(1)).put(anyString(), any(InputStream.class), anyLong(), eq(false));
        assertArrayEquals(new byte[]{1, 2}, bytes.get(service.complete(id, 9000021L).getFilePath().substring("http://test/media/".length())));
    }

    @Test
    void concurrentCompleteIsBusyThenReplaysTheOnlyMedia() throws Exception {
        String id = initialize(1);
        service.uploadChunk(id, 0, 1, chunk(1), 9000021L);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        when(objects.put(anyString(), any(InputStream.class), anyLong(), eq(true))).thenAnswer(call -> {
            bytes.put(call.getArgument(0), call.getArgument(1, InputStream.class).readAllBytes());
            entered.countDown(); await(release); return objects.url(call.getArgument(0));
        });
        CompletableFuture<MediaFile> first = async(() -> service.complete(id, 9000021L));
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            assertCode(ErrorCode.UPLOAD_BUSY, () -> service.complete(id, 9000021L));
            assertThrows(SecurityException.class, () -> service.status(id, 9000022L));
        } finally { release.countDown(); }
        MediaFile result = first.get(10, TimeUnit.SECONDS);
        assertEquals(result.getId(), service.complete(id, 9000021L).getId());
        assertTrue(service.status(id, 9000021L).completed());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM media_files WHERE upload_id=?", Integer.class, id));
    }

    @Test
    void validWriterProtectsExpiryButCannotChangeTheWinningPartAfterLosingItsLease() throws Exception {
        String id = initialize(1);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        AtomicReference<String> lateKey = new AtomicReference<>();
        when(objects.put(anyString(), any(InputStream.class), anyLong(), eq(false))).thenAnswer(call -> {
            byte[] body = call.getArgument(1, InputStream.class).readAllBytes();
            if (first.getAndSet(false)) { lateKey.set(call.getArgument(0)); entered.countDown(); await(release); }
            bytes.put(call.getArgument(0), body); return objects.url(call.getArgument(0));
        });
        CompletableFuture<Void> late = async(() -> { service.uploadChunk(id, 0, 1, chunk(9), 9000021L); return null; });
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            jdbc.update("UPDATE upload_sessions SET expires_at=0 WHERE upload_id=?", id);
            assertEquals(Set.of(), service.uploadedChunks(id, 9000021L));
            assertEquals("RECEIVING", store.read(id, 9000021L).state);
            service.uploadChunk(id, 0, 1, chunk(1), 9000021L);
            assertCode(ErrorCode.UPLOAD_BUSY, () -> service.complete(id, 9000021L));
            store.locked(id, null, row -> { row.ledger.getOperations().values().forEach(op -> { if (op.getKey().equals(lateKey.get())) op.setLeaseUntil(0); }); return null; });
            MediaFile result = service.complete(id, 9000021L);
            assertArrayEquals(new byte[]{1}, bytes.get(result.getFilePath().substring("http://test/media/".length())));
        } finally { release.countDown(); }
        assertInstanceOf(BusinessException.class, assertThrows(java.util.concurrent.ExecutionException.class, () -> late.get(10, TimeUnit.SECONDS)).getCause());
        makeCleanupDue(id);
        new UploadCleanupService(store, objects, properties).cleanupNow(id);
        assertFalse(bytes.containsKey(lateKey.get()));
        assertTrue(service.status(id, 9000021L).completed());
    }

    @Test
    void expiredSessionClosesDurablyAndDoesNotAcceptMorePuts() throws Exception {
        String id = initialize(1);
        service.uploadChunk(id, 0, 1, chunk(3), 9000021L);
        jdbc.update("UPDATE upload_sessions SET expires_at=0 WHERE upload_id=?", id);
        assertCode(ErrorCode.UPLOAD_SESSION_UNAVAILABLE, () -> service.status(id, 9000021L));
        assertEquals("CLOSED", store.read(id, 9000021L).state);
        assertCode(ErrorCode.UPLOAD_SESSION_UNAVAILABLE, () -> service.uploadChunk(id, 0, 1, chunk(3), 9000021L));
        new UploadCleanupService(store, objects, properties).cleanupNow(id);
        assertEquals("DONE", store.read(id, null).cleanupStatus);
        assertTrue(bytes.isEmpty());
        verify(objects, times(1)).put(anyString(), any(InputStream.class), anyLong(), anyBoolean());
    }

    @Test
    void cleanupBudgetSurvivesRestartAndExplicitRetryKeepsAdoptedAndOtherSessionObjects() throws Exception {
        String id = initialize(1), control = initialize(1);
        service.uploadChunk(control, 0, 1, chunk(7), 9000021L);
        service.uploadChunk(id, 0, 1, chunk(1), 9000021L);
        MediaFile result = service.complete(id, 9000021L);
        String adopted = result.getFilePath().substring("http://test/media/".length());
        doThrow(new IllegalStateException("fixture deletion outage")).when(objects).remove(anyString());
        UploadCleanupService cleanup = new UploadCleanupService(store, objects, properties);
        for (int i = 0; i < 5; i++) { makeCleanupDue(id); cleanup.cleanupNow(id); }
        assertEquals("EXHAUSTED", store.read(id, null).cleanupStatus);
        service.close(); service = new ChunkUploadService(store, objects, mediaService, properties);
        cleanup = new UploadCleanupService(store, objects, properties);
        cleanup.cleanupNow(id);
        verify(objects, times(5)).remove(anyString());
        assertEquals(1, cleanup.retryExhausted(id));
        doAnswer(call -> { bytes.remove(call.getArgument(0)); return null; }).when(objects).remove(anyString());
        cleanup.cleanupNow(id);
        assertEquals("DONE", store.read(id, null).cleanupStatus);
        assertTrue(bytes.containsKey(adopted));
        assertEquals(Set.of(0), service.uploadedChunks(control, 9000021L));
        assertEquals(2, bytes.size());
    }

    @Test
    void unknownPutCannotBecomeDoneBecauseDeletionSucceededOrObjectsAreAbsent() throws Exception {
        String id = initialize(1);
        when(objects.put(anyString(), any(InputStream.class), anyLong(), eq(false))).thenThrow(new IOException("unknown fixture PUT result"));
        assertThrows(IOException.class, () -> service.uploadChunk(id, 0, 1, chunk(3), 9000021L));
        jdbc.update("UPDATE upload_sessions SET expires_at=0 WHERE upload_id=?", id);
        UploadCleanupService cleanup = new UploadCleanupService(store, objects, properties);
        for (int i = 0; i < 5; i++) { makeCleanupDue(id); cleanup.cleanupNow(id); }
        UploadSessionStore.Session row = store.read(id, null);
        assertEquals("CLOSED", row.state);
        assertEquals("EXHAUSTED", row.cleanupStatus);
        UploadLedger.Operation operation = row.ledger.getOperations().values().iterator().next();
        assertFalse(operation.isCleanupDone());
        assertEquals("UNKNOWN", operation.getWriteState());
        assertEquals("REMOTE_WRITE_UNSETTLED", operation.getError());
        assertEquals(5, operation.getAttempts());
        assertTrue(bytes.isEmpty());
    }

    @Test
    void putSettlingAfterDeletionCannotMakeThatDeletionTheFinalCleanup() throws Exception {
        String id = initialize(1);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicReference<String> key = new AtomicReference<>();
        when(objects.put(anyString(), any(InputStream.class), anyLong(), eq(false))).thenAnswer(call -> {
            byte[] content = call.getArgument(1, InputStream.class).readAllBytes();
            key.set(call.getArgument(0));
            entered.countDown();
            await(release);
            bytes.put(key.get(), content);
            return objects.url(key.get());
        });
        CompletableFuture<Void> late = async(() -> { service.uploadChunk(id, 0, 1, chunk(3), 9000021L); return null; });
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            store.locked(id, null, row -> {
                row.expiresAt = 0;
                row.ledger.getOperations().values().forEach(op -> op.setLeaseUntil(0));
                return null;
            });
            doAnswer(call -> {
                bytes.remove(call.getArgument(0));
                release.countDown();
                assertInstanceOf(BusinessException.class, assertThrows(java.util.concurrent.ExecutionException.class,
                        () -> late.get(10, TimeUnit.SECONDS)).getCause());
                return null;
            }).when(objects).remove(anyString());
            UploadCleanupService cleanup = new UploadCleanupService(store, objects, properties);
            cleanup.cleanupNow(id);
            UploadLedger.Operation operation = store.read(id, null).ledger.getOperations().values().iterator().next();
            assertTrue(bytes.containsKey(key.get()));
            assertEquals("SETTLED", operation.getWriteState());
            assertFalse(operation.isCleanupDone());
            assertEquals("PENDING", store.read(id, null).cleanupStatus);
            doAnswer(call -> { bytes.remove(call.getArgument(0)); return null; }).when(objects).remove(anyString());
            makeCleanupDue(id);
            cleanup.cleanupNow(id);
            assertEquals("DONE", store.read(id, null).cleanupStatus);
            assertFalse(bytes.containsKey(key.get()));
        } finally { release.countDown(); }
    }

    @Test
    void cleanupInvalidationWinsAgainstAPausedMergeAndOnlyANewOperationCanPublish() throws Exception {
        String id = initialize(1);
        service.uploadChunk(id, 0, 1, chunk(1, 2), 9000021L);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        AtomicReference<String> candidate = new AtomicReference<>();
        when(objects.put(anyString(), any(InputStream.class), anyLong(), eq(true))).thenAnswer(call -> {
            bytes.put(call.getArgument(0), call.getArgument(1, InputStream.class).readAllBytes());
            if (first.getAndSet(false)) { candidate.set(call.getArgument(0)); entered.countDown(); await(release); }
            return objects.url(call.getArgument(0));
        });
        CompletableFuture<MediaFile> old = async(() -> service.complete(id, 9000021L));
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            store.locked(id, null, row -> { row.ledger.getOperations().get(row.ledger.getMergeOperation()).setLeaseUntil(0); return null; });
            new UploadCleanupService(store, objects, properties).cleanupNow(id);
            assertFalse(bytes.containsKey(candidate.get()));
        } finally { release.countDown(); }
        assertInstanceOf(BusinessException.class, assertThrows(java.util.concurrent.ExecutionException.class, () -> old.get(10, TimeUnit.SECONDS)).getCause());
        assertNull(store.binding(id));
        MediaFile result = service.complete(id, 9000021L);
        makeCleanupDue(id); new UploadCleanupService(store, objects, properties).cleanupNow(id);
        assertTrue(bytes.containsKey(result.getFilePath().substring("http://test/media/".length())));
        assertFalse(bytes.containsKey(candidate.get()));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM media_files WHERE upload_id=?", Integer.class, id));
    }

    @Test
    void lostCommitAcknowledgementReadsTheBindingAndDeletedBindingNeverResurrects() throws Exception {
        String id = initialize(1);
        service.uploadChunk(id, 0, 1, chunk(4), 9000021L);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        Map<String, String> cache = new ConcurrentHashMap<>();
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenAnswer(call -> cache.get(call.getArgument(0)));
        when(values.setIfAbsent(anyString(), anyString())).thenAnswer(call ->
                cache.putIfAbsent(call.getArgument(0), call.getArgument(1)) == null);
        doAnswer(call -> { cache.put(call.getArgument(0), call.getArgument(1)); return null; })
                .when(values).set(anyString(), anyString());
        doAnswer(call -> { cache.put(call.getArgument(0), call.getArgument(1)); return null; })
                .when(values).set(anyString(), anyString(), anyLong(), any(TimeUnit.class));
        when(redis.delete(anyString())).thenAnswer(call -> cache.remove(call.getArgument(0)) != null);
        MediaService cachedMedia = new MediaService(mediaMapper, redis, mock(MinioUtils.class),
                new ObjectMapper().findAndRegisterModules(), lifecycle, mock(MediaCleanupService.class),
                mock(AgentCheckpointMapper.class), mock(TaskEventService.class));
        cachedMedia.listByUser(9000021L);
        UploadSessionStore uncertain = spy(store);
        AtomicBoolean lost = new AtomicBoolean();
        doAnswer(call -> {
            Object result = call.callRealMethod();
            if (store.binding(id) != null && lost.compareAndSet(false, true)) throw new IllegalStateException("fixture lost commit acknowledgement");
            return result;
        }).when(uncertain).locked(eq(id), any(), any());
        service.close(); service = new ChunkUploadService(uncertain, objects, cachedMedia, properties);
        MediaFile result = service.complete(id, 9000021L);
        assertTrue(lost.get());
        assertTrue(cachedMedia.listByUser(9000021L).stream().anyMatch(row -> row.getId().equals(result.getId())),
                "A recovered completion must be visible even when the user list was cached before the commit");
        assertTrue(bytes.containsKey(result.getFilePath().substring("http://test/media/".length())));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM media_files WHERE upload_id=?", Integer.class, id));
        jdbc.update("UPDATE media_files SET deleted=1,deleted_at=CURRENT_TIMESTAMP WHERE id=?", result.getId());
        assertNotNull(store.binding(id));
        assertThrows(NoSuchElementException.class, () -> service.complete(id, 9000021L));
        assertThrows(NoSuchElementException.class, () -> service.status(id, 9000021L));
        assertThrows(NoSuchElementException.class, () -> service.uploadChunk(id, 0, 1, chunk(4), 9000021L));
    }

    private void makeCleanupDue(String id) {
        store.locked(id, null, row -> { row.ledger.getOperations().values().forEach(op -> op.setNextAttempt(0)); return null; });
    }

    @Test
    void corruptStoredPartCannotPublishDifferentBytesFromTheConfirmedDigest() throws Exception {
        String id = initialize(1);
        service.uploadChunk(id, 0, 1, chunk(1, 2, 3), 9000021L);
        String key = store.read(id, null).ledger.getParts().get(0).key();
        bytes.put(key, new byte[]{8, 9});
        assertThrows(IOException.class, () -> service.complete(id, 9000021L));
        assertNull(store.binding(id));
        assertEquals(Set.of(0), service.uploadedChunks(id, 9000021L));
    }
    private static void assertCode(ErrorCode expected, org.junit.jupiter.api.function.Executable action) {
        assertEquals(expected, assertThrows(BusinessException.class, action).errorCode());
    }
    private static void await(CountDownLatch latch) throws InterruptedException {
        if (!latch.await(15, TimeUnit.SECONDS)) throw new AssertionError("fixture barrier timed out");
    }
    private static <T> CompletableFuture<T> async(Callable<T> action) {
        return CompletableFuture.supplyAsync(() -> { try { return action.call(); } catch (Exception error) { throw new java.util.concurrent.CompletionException(error); } });
    }

    private String initialize(int total) throws Exception {
        String id = service.initialize("s2-integration.mp4", total, 9000021L);
        fixtures.add(id);
        return id;
    }

    private MockMultipartFile chunk(int... values) {
        byte[] content = new byte[values.length];
        for (int i = 0; i < values.length; i++) content[i] = (byte) values[i];
        return new MockMultipartFile("file", content);
    }

    @Configuration
    @Import(MediaLifecycleMysqlIntegrationTest.Config.class)
    static class Config {
        @Bean UploadProperties uploadProperties() { return new UploadProperties(); }
        @Bean UploadSessionStore uploadStore(JdbcTemplate jdbc, PlatformTransactionManager tx,
                                             ObjectMapper json, MediaFileMapper media, UploadProperties properties) {
            return new UploadSessionStore(jdbc, tx, json, media, properties);
        }
        @Bean UploadObjectStore objects() { return mock(UploadObjectStore.class); }
        @Bean MediaService mediaService(MediaLifecycleService lifecycle) {
            MediaService service = mock(MediaService.class);
            when(service.normalizeVideoFilename(anyString())).thenAnswer(call -> call.getArgument(0));
            when(service.requireOwnedMedia(anyLong(), anyLong())).thenAnswer(call ->
                    lifecycle.requireOwned(call.getArgument(0), call.getArgument(1)));
            return service;
        }
    }
}
