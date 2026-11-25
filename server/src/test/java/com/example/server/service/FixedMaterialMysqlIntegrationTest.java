package com.example.server.service;

import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.dto.AgentState;
import com.example.server.dto.FixedMediaMaterials;
import com.example.server.dto.MediaCleanupResource;
import com.example.server.entity.MediaFile;
import com.example.server.exception.BusinessException;
import com.example.server.entity.FailedAnalysisTask;
import com.example.server.mapper.AgentCheckpointMapper;
import com.example.server.mapper.FailedAnalysisTaskMapper;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.repository.AgentCheckpointRepository;
import com.example.server.utils.MinioUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.minio.MinioClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** 真实 MySQL/MinIO 的发布、删除与候选清理接缝；不调用平台或模型。 */
@SpringJUnitConfig(MediaLifecycleMysqlIntegrationTest.Config.class)
@EnabledIfEnvironmentVariable(named = "S1_MYSQL_INTEGRATION", matches = "true")
class FixedMaterialMysqlIntegrationTest {
    @Autowired MediaFileMapper media;
    @Autowired AgentCheckpointMapper checkpoints;
    @Autowired FailedAnalysisTaskMapper failedMapper;
    @Autowired MediaLifecycleService lifecycle;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    final List<Long> fixtures = new ArrayList<>();
    final List<String> objectKeys = new ArrayList<>();
    final okhttp3.OkHttpClient http = new okhttp3.OkHttpClient.Builder().callTimeout(Duration.ofSeconds(15)).build();

    MinioUtils objects() {
        String endpoint = System.getenv().getOrDefault("MINIO_ENDPOINT", "http://127.0.0.1:9000");
        MinioClient client = MinioClient.builder().endpoint(endpoint)
                .credentials(System.getenv("MINIO_ACCESS_KEY"), System.getenv("MINIO_SECRET_KEY"))
                .httpClient(http).build();
        return new MinioUtils(client, client, System.getenv().getOrDefault("MINIO_BUCKET", "media"), endpoint);
    }

    FixedMaterialStore store(Clock clock) {
        return new FixedMaterialStore(media, checkpoints, lifecycle, objects(), json, transactions, clock);
    }

    Long fixture() {
        MediaFile row = new MediaFile();
        row.setUserId(9000004L); row.setFilename("s4-fixed-material-test.mp4");
        row.setStatus("COMPLETED"); row.setFilePath("test://s4-fixture"); row.setUploadTime(LocalDateTime.now());
        assertEquals(1, media.insert(row)); fixtures.add(row.getId()); return row.getId();
    }

    FixedMediaMaterials candidate() {
        var text = new FixedMediaMaterials.TextMaterial("ASR", "zh", null, "SEGMENT", "text",
                new byte[]{1, 2, 3}, List.of(new FixedMediaMaterials.TextObservation(0, 1400,
                "raw text", "saved text", "SEGMENT", "VALID")), List.of());
        var context = FixedMaterialContext.compose("test://source", text, List.of());
        var unsigned = new FixedMediaMaterials("1", null, "1", "1", text, List.of(), context);
        return new FixedMediaMaterials("1", FixedMaterialFingerprint.calculate(unsigned), "1", "1", text, List.of(), context);
    }

    FixedMediaMaterials candidateWithFrame(String objectUrl, byte[] bytes) {
        var frame = new FixedMediaMaterials.FrameMaterial(1400, FixedMaterialFingerprint.sha256(bytes),
                "", "EMPTY", objectUrl, "AVAILABLE");
        var text = new FixedMediaMaterials.TextMaterial("ASR", "zh", null, "SEGMENT", "text",
                new byte[]{1, 2, 3}, List.of(new FixedMediaMaterials.TextObservation(0, 1400,
                "raw text", "saved text", "SEGMENT", "VALID")), List.of());
        var context = FixedMaterialContext.compose("test://source", text, List.of(frame));
        var unsigned = new FixedMediaMaterials("1", null, "1", "1", text, List.of(frame), context);
        return new FixedMediaMaterials("1", FixedMaterialFingerprint.calculate(unsigned), "1", "1", text,
                List.of(frame), context);
    }

    FixedMaterialStore.BuildClaim claim(FixedMaterialStore store, Long id, String goal) {
        return store.claimBuild(store.claimExecution(id, goal, AnalysisMode.GENERAL, store.admit(id, goal, AnalysisMode.GENERAL)));
    }

    @AfterEach
    void removeOnlyOwnedFixtures() {
        try {
            for (Long id : fixtures) {
                MediaFile row = media.selectTombstone(id);
                if (row != null) for (var item : lifecycle.manifest(row).items)
                    if ("OBJECT".equals(item.resource.kind())) objects().removeFile(item.resource.reference());
                jdbc.update("DELETE FROM agent_checkpoints WHERE media_id=?", id);
                jdbc.update("DELETE FROM failed_analysis_tasks WHERE media_id=?", id);
                jdbc.update("DELETE FROM media_files WHERE id=?", id);
            }
            for (String key : objectKeys) objects().removeObject(key);
        } finally { http.connectionPool().evictAll(); http.dispatcher().executorService().shutdown(); }
    }

    @Test
    void phaseRecoveryAcceptsSameAdmissionAndInputButRejectsOldExecutionAndNewAdmission() {
        Long id = fixture();
        String fingerprint = "a".repeat(64);
        jdbc.update("UPDATE media_files SET fixed_materials_fingerprint=? WHERE id=?", fingerprint, id);
        var redis = mock(StringRedisTemplate.class);
        var repository = new AgentCheckpointRepository(redis, json, checkpoints, lifecycle);
        var epoch = Instant.parse("2026-11-24T00:00:00Z");
        var first = new AnalysisWorkService(media, checkpoints, json, transactions, Clock.fixed(epoch, ZoneOffset.UTC));
        var firstCheckpoints = new AgentCheckpointService(redis, json, repository, lifecycle, first);
        var msg = new AnalysisTaskMsg(id, AnalysisTaskMsg.START_ANALYSIS, "media", "recover", "LEARNING");
        first.admit(msg, () -> false, () -> {});
        var firstExecution = first.claim(msg, () -> {});
        first.bindInput(firstExecution, fingerprint);
        var savedPlan = new AgentState.AgentPlan("recover", List.of("saved phase"));
        firstCheckpoints.savePlan(firstExecution, "recover", AnalysisMode.LEARNING, savedPlan);
        assertEquals(savedPlan, firstCheckpoints.loadPlan(id, "recover", AnalysisMode.LEARNING));

        var resumed = new AnalysisWorkService(media, checkpoints, json, transactions,
                Clock.fixed(epoch.plusSeconds(121), ZoneOffset.UTC));
        var resumedCheckpoints = new AgentCheckpointService(redis, json, repository, lifecycle, resumed);
        var takeover = resumed.claim(msg, () -> {});
        assertEquals(savedPlan, resumedCheckpoints.loadPlan(takeover, "recover", AnalysisMode.LEARNING));
        assertThrows(FixedMaterialStore.MaterialCoordinationException.class,
                () -> resumedCheckpoints.savePlan(firstExecution, "recover", AnalysisMode.LEARNING, savedPlan));
        resumed.complete(takeover, () -> {});
        assertNull(resumed.claim(msg, () -> fail()));

        var next = new AnalysisTaskMsg(id, AnalysisTaskMsg.START_ANALYSIS, "media", "recover", "LEARNING");
        resumed.admit(next, () -> false, () -> {});
        var nextExecution = resumed.claim(next, () -> {});
        resumed.bindInput(nextExecution, fingerprint);
        assertNull(resumedCheckpoints.loadPlan(nextExecution, "recover", AnalysisMode.LEARNING));
    }

    @Test
    void pendingAdmissionExpiresBeforeFirstClaimAndLateMessageCannotReplaceNewWork() {
        Long id = fixture();
        Instant start = Instant.parse("2026-11-24T00:00:00Z");
        var original = new AnalysisWorkService(media, checkpoints, json, transactions, Clock.fixed(start, ZoneOffset.UTC));
        var message = new AnalysisTaskMsg(id, AnalysisTaskMsg.START_ANALYSIS, "media", "late", "REVIEW");
        assertEquals(AnalysisWorkService.Admission.CREATED, original.admit(message, () -> false, () -> {}));
        assertEquals(AnalysisWorkService.Admission.UNKNOWN, original.inspect(message, () -> true));

        var expired = new AnalysisWorkService(media, checkpoints, json, transactions,
                Clock.fixed(start.plusSeconds(300), ZoneOffset.UTC));
        assertFalse(expired.confirm(message, true));
        assertThrows(FixedMaterialStore.AuthorizationRejectedException.class, () -> expired.claim(message, () -> fail()));

        var replacement = new AnalysisTaskMsg(id, AnalysisTaskMsg.START_ANALYSIS, "media", "late", "REVIEW");
        assertEquals(AnalysisWorkService.Admission.CREATED, expired.admit(replacement, () -> false, () -> {}));
        assertNotEquals(message.getAdmissionId(), replacement.getAdmissionId());
        assertThrows(FixedMaterialStore.AuthorizationRejectedException.class, () -> expired.claim(message, () -> fail()));
        assertNotNull(expired.claim(replacement, () -> {}));
    }

    @Test
    void terminalFailureKeepsItsNotificationLedgerPendingAcrossServiceRestart() {
        Long id = fixture();
        var ledger = new FailedAnalysisTaskLedger(failedMapper);
        var first = new AnalysisWorkService(media, checkpoints, json, transactions,
                Clock.systemUTC(), null, ledger);
        var message = new AnalysisTaskMsg(id, AnalysisTaskMsg.START_ANALYSIS, "media", "terminal", "GENERAL");
        first.admit(message, () -> false, () -> {});
        var execution = first.claim(message, () -> {});
        first.fail(execution, true, false, attempts -> {
            assertEquals(1, attempts);
            ledger.record(message, attempts, new IllegalStateException("terminal"), "broker-terminal");
        });

        var restarted = new AnalysisWorkService(media, checkpoints, json, transactions,
                Clock.systemUTC(), null, ledger);
        assertNull(restarted.claim(message, () -> fail("failed work must not be executed again")));
        FailedAnalysisTask failure = failedMapper.findLatestForAdmission(id, message.getAdmissionId());
        assertNotNull(failure);
        assertEquals(FailedAnalysisTaskLedger.NOTIFY_PENDING, failure.getNotifyStatus());
        assertEquals("broker-terminal", failure.getBrokerMessageId());

        var replacement = new AnalysisTaskMsg(id, AnalysisTaskMsg.START_ANALYSIS, "media", "terminal", "GENERAL");
        first.admit(replacement, () -> false, () -> {});
        assertThrows(FixedMaterialStore.AuthorizationRejectedException.class,
                () -> new AnalysisWorkService(media, checkpoints, json, transactions,
                        Clock.systemUTC(), null, ledger).claim(message, () -> fail()));
    }

    @Test
    void concurrentAdmissionAndBuildClaimsHaveExactlyOneOwner() throws Exception {
        Long id = fixture();
        var store = store(Clock.systemUTC());
        CountDownLatch start = new CountDownLatch(1);
        List<CompletableFuture<String>> admissions = new ArrayList<>();
        for (int i = 0; i < 4; i++) admissions.add(CompletableFuture.supplyAsync(() -> {
            await(start); return store.admit(id, "same goal", AnalysisMode.GENERAL);
        }));
        start.countDown();
        var ids = new java.util.HashSet<String>();
        for (var admission : admissions) ids.add(admission.get(10, TimeUnit.SECONDS));
        assertEquals(1, ids.size());
        CountDownLatch run = new CountDownLatch(1);
        List<CompletableFuture<Boolean>> executions = new ArrayList<>();
        for (int i = 0; i < 4; i++) executions.add(CompletableFuture.supplyAsync(() -> {
            await(run);
            try { store.claimExecution(id, "same goal", AnalysisMode.GENERAL, ids.iterator().next()); return true; }
            catch (FixedMaterialStore.MaterialCoordinationException busy) { return false; }
        }));
        run.countDown();
        int owners = 0;
        for (var result : executions) if (result.get(10, TimeUnit.SECONDS)) owners++;
        assertEquals(1, owners);
        var one = store.claimExecution(id, "one", AnalysisMode.GENERAL, store.admit(id, "one", AnalysisMode.GENERAL));
        var two = store.claimExecution(id, "two", AnalysisMode.REVIEW, store.admit(id, "two", AnalysisMode.REVIEW));
        CountDownLatch build = new CountDownLatch(1);
        var first = CompletableFuture.supplyAsync(() -> tryBuild(store, one, build));
        var second = CompletableFuture.supplyAsync(() -> tryBuild(store, two, build));
        build.countDown();
        assertNotEquals(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
    }

    @Test
    void completedRedeliveryReturnsNullButStaleAdmissionCannotClaimAgain() {
        Long id = fixture();
        var store = store(Clock.systemUTC());
        String firstAdmission = store.admit(id, "completed redelivery", AnalysisMode.GENERAL);
        var firstExecution = store.claimExecution(id, "completed redelivery", AnalysisMode.GENERAL,
                firstAdmission);
        store.finishExecution(firstExecution);

        // 同一 admission 的重复投递只读取已持久化结果，不再制造新的执行代次。
        assertNull(store.claimExecution(id, "completed redelivery", AnalysisMode.GENERAL, firstAdmission));

        // 新受理会切换 admission；旧消息不能借 finished 状态绕过当前受理身份。
        String nextAdmission = store.admit(id, "completed redelivery", AnalysisMode.GENERAL);
        assertNotEquals(firstAdmission, nextAdmission);
        assertThrows(FixedMaterialStore.AuthorizationRejectedException.class,
                () -> store.claimExecution(id, "completed redelivery", AnalysisMode.GENERAL, firstAdmission));
        assertNotNull(store.claimExecution(id, "completed redelivery", AnalysisMode.GENERAL, nextAdmission));
    }

    @Test
    void snapshotSurvivesRestartAndCorruptionCannotTriggerRebuild() {
        Long id = fixture(); var store = store(Clock.systemUTC());
        var claim = claim(store, id, "read");
        store.publish(claim, candidate());
        assertEquals(candidate().context(), store(Clock.systemUTC()).read(id).context());
        assertEquals(candidate().fingerprint(), media.selectById(id).getFixedMaterialsFingerprint());
        store.abandon(claim);
        var cleanup = cleanup(); cleanup.cleanupNow(id);
        assertEquals(candidate().context(), store.read(id).context());
        jdbc.update("UPDATE agent_checkpoints SET payload='{}' WHERE media_id=? AND checkpoint_key='media:fixed-materials'", id);
        assertThrows(BusinessException.class, () -> store.read(id));
    }

    @Test
    void replacedExecutionAndDeletionFenceLatePublish() {
        Long id = fixture(); Clock now = Clock.systemUTC(); var first = store(now);
        var old = claim(first, id, "goal");
        var replacement = store(Clock.offset(now, Duration.ofSeconds(121)));
        var next = replacement.claimBuild(replacement.claimExecution(id, "goal", AnalysisMode.GENERAL, old.execution().admissionId()));
        assertThrows(FixedMaterialStore.MaterialCoordinationException.class, () -> replacement.publish(old, candidate()));
        lifecycle.markDeleted(id, 9000004L, List.of(), () -> checkpoints.deleteByMediaId(id));
        assertThrows(FixedMaterialStore.MaterialCoordinationException.class, () -> replacement.publish(next, candidate()));
    }

    @Test
    void liveUnknownCandidateStaysBlockedAcrossRestartUntilWriteIsKnownSettled() throws Exception {
        Long id = fixture(); String key = "media/" + id + "/materials/test-" + java.util.UUID.randomUUID();
        objectKeys.add(key);
        var object = objects();
        String token = lifecycle.reserveCandidate(id, "attempt", new MediaCleanupResource("OBJECT", object.objectUrl(key)), Duration.ofSeconds(120));
        java.nio.file.Path input = java.nio.file.Files.createTempFile("s4-candidate-", ".dat");
        try {
            java.nio.file.Files.write(input, new byte[]{4, 5, 6}); object.uploadLocalObject(input.toFile(), key);
        } finally { java.nio.file.Files.deleteIfExists(input); }
        lifecycle.settleCandidate(id, token, false); lifecycle.abandonCandidates(id, "attempt");
        cleanup().cleanupNow(id);
        assertEquals("UNSETTLED", media.selectById(id).getCleanupStatus());
        java.io.ByteArrayOutputStream retained = new java.io.ByteArrayOutputStream(); object.copyObjectTo(key, retained);
        assertArrayEquals(new byte[]{4, 5, 6}, retained.toByteArray());
        cleanup().retryExhausted(id); cleanup().cleanupNow(id);
        assertEquals("UNSETTLED", media.selectById(id).getCleanupStatus());
        lifecycle.settleCandidate(id, token, true); cleanup().cleanupNow(id);
        assertEquals("DONE", media.selectById(id).getCleanupStatus());
        new ObjectMediaCleanupHandler(object).confirmAbsent(object.objectUrl(key));
        assertTrue(lifecycle.isActive(id));
    }

    @Test
    void deletionAfterSuccessfulPutPreventsAdoptionAndEventuallyRemovesTheCandidate() throws Exception {
        Long id = fixture();
        MinioUtils delayed = org.mockito.Mockito.spy(objects());
        org.mockito.Mockito.doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            lifecycle.markDeleted(id, 9000004L, List.of(), () -> checkpoints.deleteByMediaId(id));
            return result;
        }).when(delayed).uploadLocalObject(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString());
        var store = new FixedMaterialStore(media, checkpoints, lifecycle, delayed, json, transactions);
        var claim = claim(store, id, "delete while uploading");
        assertThrows(FixedMaterialStore.MaterialCoordinationException.class, () -> store.publish(claim, candidate()));
        assertNull(media.selectTombstone(id).getFixedMaterialsFingerprint());
        assertNull(checkpoints.findPayload(id, "media:fixed-materials"));
        cleanup().cleanupNow(id);
        assertEquals("DONE", media.selectTombstone(id).getCleanupStatus());
    }

    @Test
    void realCommittedTransactionWithLostAcknowledgementIsRecoveredFromMysql() {
        Long id = fixture();
        var loseOnce = new java.util.concurrent.atomic.AtomicBoolean(true);
        PlatformTransactionManager uncertain = new PlatformTransactionManager() {
            @Override public org.springframework.transaction.TransactionStatus getTransaction(
                    org.springframework.transaction.TransactionDefinition definition) {
                return transactions.getTransaction(definition);
            }
            @Override public void commit(org.springframework.transaction.TransactionStatus status) {
                transactions.commit(status);
                if (media.selectById(id).getFixedMaterialsFingerprint() != null && loseOnce.compareAndSet(true, false))
                    throw new IllegalStateException("synthetic lost commit acknowledgement");
            }
            @Override public void rollback(org.springframework.transaction.TransactionStatus status) {
                transactions.rollback(status);
            }
        };
        var store = new FixedMaterialStore(media, checkpoints, lifecycle, objects(), json, uncertain);
        var claim = claim(store, id, "lost acknowledgement");
        assertEquals(candidate().fingerprint(), store.publish(claim, candidate()).fingerprint());
        assertFalse(loseOnce.get());
        assertEquals(candidate().context(), store(Clock.systemUTC()).read(id).context());
        assertTrue(lifecycle.manifest(media.selectById(id)).items.stream().allMatch(item -> "ADOPTED".equals(item.candidateState)));
    }

    @Test
    void missingOrTamperedAvailableFrameFailsClosed() throws Exception {
        Long id = fixture();
        var object = objects();
        String key = "media/" + id + "/evidence-frames/s4-frame-" + java.util.UUID.randomUUID() + ".jpg";
        objectKeys.add(key);
        String url = object.objectUrl(key);
        byte[] original = new byte[]{7, 8, 9};
        java.nio.file.Path input = java.nio.file.Files.createTempFile("s4-frame-", ".jpg");
        try {
            java.nio.file.Files.write(input, original);
            var store = store(Clock.systemUTC());
            var claim = claim(store, id, "frame integrity");
            String token = lifecycle.reserveCandidate(id, claim.attemptId(),
                    new MediaCleanupResource("OBJECT", url), Duration.ofSeconds(120));
            object.uploadLocalObject(input.toFile(), key);
            lifecycle.settleCandidate(id, token, true);
            store.publish(claim, candidateWithFrame(url, original));
            assertEquals(List.of(url), store.read(id).context().segments().stream()
                    .flatMap(segment -> segment.evidenceFrames().stream()).toList());

            object.removeObject(key);
            assertThrows(BusinessException.class, () -> store.read(id));

            java.nio.file.Files.write(input, new byte[]{1, 2, 3});
            object.uploadLocalObject(input.toFile(), key);
            assertThrows(BusinessException.class, () -> store.read(id));
        } finally {
            java.nio.file.Files.deleteIfExists(input);
        }
    }

    MediaCleanupService cleanup() {
        return new MediaCleanupService(media, lifecycle, transactions, List.of(new ObjectMediaCleanupHandler(objects())), 2, 1);
    }

    static boolean tryBuild(FixedMaterialStore store, FixedMaterialStore.Execution execution, CountDownLatch start) {
        await(start);
        try { store.claimBuild(execution); return true; }
        catch (FixedMaterialStore.MaterialCoordinationException busy) { return false; }
    }

    static void await(CountDownLatch latch) {
        try { if (!latch.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("barrier timeout"); }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IllegalStateException(error); }
    }
}
