package com.example.server.service;

import com.example.server.config.DatabaseClockConfig;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.dto.TaskStage;
import com.example.server.entity.AnalysisModelCall;
import com.example.server.entity.FailedAnalysisTask;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.AgentCheckpointMapper;
import com.example.server.mapper.AnalysisModelCallMapper;
import com.example.server.mapper.FailedAnalysisTaskMapper;
import com.example.server.mapper.MediaFileMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SpringJUnitConfig(MediaLifecycleMysqlIntegrationTest.Config.class)
@EnabledIfEnvironmentVariable(named = "S8_MYSQL_INTEGRATION", matches = "true")
class AnalysisRecoveryMysqlIntegrationTest {

    @Autowired MediaFileMapper media;
    @Autowired AgentCheckpointMapper checkpoints;
    @Autowired FailedAnalysisTaskMapper failedMapper;
    @Autowired AnalysisModelCallMapper callMapper;
    @Autowired MediaLifecycleService lifecycle;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;

    private final List<Long> fixtures = new ArrayList<>();

    @AfterEach
    void removeFixtures() {
        for (Long id : fixtures) {
            jdbc.update("DELETE FROM analysis_model_calls WHERE media_id = ?", id);
            jdbc.update("DELETE FROM failed_analysis_tasks WHERE media_id = ?", id);
            checkpoints.deleteByMediaId(id);
            jdbc.update("DELETE FROM media_files WHERE id = ?", id);
        }
    }

    @Test
    void thirdAttemptLeaseExpiryIsIndexedAndConvergesWithADurableFailureRow() {
        Long id = fixture();
        MutableTestClock clock = new MutableTestClock(Instant.parse("2026-11-25T00:00:00Z"));
        FailedAnalysisTaskLedger ledger = new FailedAnalysisTaskLedger(failedMapper);
        AnalysisCallLedger calls = new AnalysisCallLedger(callMapper, lifecycle);
        AnalysisWorkService work = new AnalysisWorkService(media, checkpoints, json, transactions,
                clock, null, ledger, calls);
        AnalysisTaskMsg message = message(id, "三次尝试");

        work.admit(message, () -> false, () -> {});
        claimAndFail(work, message);
        claimAndFail(work, message);
        work.claim(message, () -> {});
        String callId = UUID.randomUUID().toString();
        calls.register(id, message.getAdmissionId(), message.getAdmissionId(), "model", callId);
        clock.advance(Duration.ofSeconds(121));

        List<AgentCheckpointMapper.WorkDue> due = checkpoints.findWorkDue(LocalDateTime.now().plusYears(1), 32);
        assertTrue(due.stream().anyMatch(row -> id.equals(row.mediaId())
                && AnalysisWorkService.key("三次尝试", AnalysisMode.GENERAL).equals(row.checkpointKey())));
        assertThrows(AnalysisWorkService.AttemptsExhaustedException.class, () -> work.claim(message, () -> {}));

        var converged = work.convergeExhausted(message, current -> ledger.recordRecoveryFailure(
                id, current, current.terminalReason));

        assertNotNull(converged);
        assertEquals("ANALYSIS_ATTEMPTS_EXHAUSTED", converged.reason());
        assertEquals(TaskStage.DEAD_LETTERED, work.current(id, "三次尝试", AnalysisMode.GENERAL).stage);
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM agent_checkpoints " +
                "WHERE media_id = ? AND due_at IS NOT NULL", Integer.class, id));
        var plan = jdbc.queryForList("EXPLAIN SELECT media_id, checkpoint_key FROM agent_checkpoints " +
                "WHERE due_at IS NOT NULL AND due_at <= NOW(3) " +
                "ORDER BY due_at, media_id, checkpoint_key LIMIT 32");
        assertFalse(plan.isEmpty());
        assertEquals("idx_agent_checkpoint_due", plan.get(0).get("key"));
        FailedAnalysisTask failure = failedMapper.findLatestForAdmission(id, message.getAdmissionId());
        assertNotNull(failure);
        assertEquals(3, failure.getAttemptCount());
        assertEquals(FailedAnalysisTaskLedger.NOTIFY_PENDING, failure.getNotifyStatus());
        AnalysisModelCall registeredCall = callMapper.findByCallId(callId);
        assertEquals(AnalysisCallLedger.UNKNOWN, registeredCall.getState());
        assertEquals("CALL_LOST", registeredCall.getDiagnostic());
    }

    @Test
    void replayBindingAdvancesOnlyForTheMatchingConfirmedGeneration() {
        Long id = fixture();
        FailedAnalysisTaskLedger ledger = new FailedAnalysisTaskLedger(failedMapper);
        AnalysisTaskMsg original = message(id, "重放绑定");
        Long failureId = ledger.record(original, 1, new IllegalStateException("boom"), "broker-1");
        String replayAdmission = UUID.randomUUID().toString();

        assertTrue(ledger.bindReplay(failureId, replayAdmission));
        assertFalse(ledger.bindReplay(failureId, replayAdmission));

        ledger.markRequeued(failureId, UUID.randomUUID().toString());
        assertEquals(FailedAnalysisTaskLedger.STATUS_FAILED, ledger.require(failureId).getStatus());
        ledger.markRequeued(failureId, replayAdmission);
        FailedAnalysisTask requeued = ledger.require(failureId);
        assertEquals(FailedAnalysisTaskLedger.STATUS_REQUEUED, requeued.getStatus());
        assertEquals(replayAdmission, requeued.getReplayAdmissionId());
        assertEquals(original.getAdmissionId(), requeued.getAdmissionId());
        assertEquals("broker-1", requeued.getBrokerMessageId());
    }

    @Test
    void notificationClaimIsConditionalAndRetainsDiagnostics() {
        Long id = fixture();
        FailedAnalysisTaskLedger ledger = new FailedAnalysisTaskLedger(failedMapper);
        Long failureId = ledger.record(message(id, "通知"), 1,
                new IllegalStateException("boom"), null);
        LocalDateTime now = LocalDateTime.now(DatabaseClockConfig.DEFAULT_CLOCK);

        assertTrue(ledger.claimNotification(failureId, now, now.plusSeconds(60)));
        assertFalse(ledger.claimNotification(failureId, now, now.plusSeconds(60)));
        ledger.markNotifyRetry(failureId, now.plusSeconds(60), "BROKER_UNAVAILABLE");

        FailedAnalysisTask retry = ledger.require(failureId);
        assertEquals(FailedAnalysisTaskLedger.NOTIFY_PENDING, retry.getNotifyStatus());
        assertEquals(1, retry.getNotifyAttempts());
        assertEquals("BROKER_UNAVAILABLE", retry.getNotifyLastError());
    }

    @Test
    void invalidatedPendingNotificationEndsWithoutAClaimToken() {
        Long id = fixture();
        FailedAnalysisTaskLedger ledger = new FailedAnalysisTaskLedger(failedMapper);
        Long failureId = ledger.record(message(id, "通知失效"), 1,
                new IllegalStateException("boom"), null);

        ledger.endNotification(failureId, FailedAnalysisTaskLedger.NOTIFY_INVALID,
                "WORK_REPLACED");

        FailedAnalysisTask ended = ledger.require(failureId);
        assertEquals(FailedAnalysisTaskLedger.NOTIFY_INVALID, ended.getNotifyStatus());
        assertEquals("WORK_REPLACED", ended.getNotifyLastError());
        assertNull(ended.getNotifyNextAt());
    }

    @Test
    void callLedgerSettlesLateReceiptOnceAndKeepsTheUnknownDiagnostic() {
        Long id = fixture();
        AnalysisCallLedger ledger = new AnalysisCallLedger(callMapper, lifecycle);
        String callId = UUID.randomUUID().toString();
        ledger.register(id, "admission", "operation", "model", callId);

        assertTrue(ledger.settle(callId, AnalysisCallLedger.UNKNOWN, 0, 0, "MODEL_TIMEOUT"));
        assertTrue(ledger.settleLate(callId, 42, 0.5));
        assertFalse(ledger.settleLate(callId, 42, 0.5));

        AnalysisModelCall call = callMapper.findByCallId(callId);
        assertEquals(AnalysisCallLedger.SETTLED_LATE, call.getState());
        assertEquals(42, call.getTokens());
        assertEquals(0.5, call.getCost());
        assertEquals("MODEL_TIMEOUT", call.getDiagnostic());

        MediaLifecycleService deleted = mock(MediaLifecycleService.class);
        when(deleted.requireActive(id)).thenThrow(new NoSuchElementException("deleted"));
        assertThrows(NoSuchElementException.class,
                () -> new AnalysisCallLedger(callMapper, deleted).settleLate(callId, 1, 0.1));
    }

    private int claimAndFail(AnalysisWorkService work, AnalysisTaskMsg message) {
        var execution = work.claim(message, () -> {});
        work.fail(execution, false, false, attempts -> { });
        return work.current(message.getMediaId(), message.getUserGoal(), AnalysisMode.GENERAL).attempts;
    }

    private AnalysisTaskMsg message(Long mediaId, String goal) {
        AnalysisTaskMsg message = new AnalysisTaskMsg(mediaId, AnalysisTaskMsg.START_ANALYSIS,
                "hash", goal, AnalysisMode.GENERAL.name());
        message.setProtocolVersion(AnalysisWorkService.PROTOCOL);
        message.setAdmissionId(UUID.randomUUID().toString());
        return message;
    }

    private Long fixture() {
        MediaFile row = new MediaFile();
        row.setUserId(9000008L);
        row.setFilename("s8-recovery-fixture.mp4");
        row.setStatus("COMPLETED");
        row.setFilePath("test://s8-recovery");
        row.setUploadTime(LocalDateTime.now());
        assertEquals(1, media.insert(row));
        fixtures.add(row.getId());
        return row.getId();
    }
}
