package com.example.server.service;

import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.dto.TaskStage;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.AgentCheckpointMapper;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.utils.AnalysisTaskKeys;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AnalysisWorkRecoveryTest {

    private final Map<String, String> persisted = new HashMap<>();
    private final FailedAnalysisTaskLedger ledger = mock(FailedAnalysisTaskLedger.class);
    private final MutableTestClock clock = new MutableTestClock(Instant.parse("2026-01-01T00:00:00Z"));
    private final ObjectMapper json = new ObjectMapper();
    private AnalysisWorkService work;

    @BeforeEach
    void setup() {
        MediaFileMapper media = mock(MediaFileMapper.class);
        when(media.lockById(anyLong())).thenAnswer(call -> mediaRow(call.getArgument(0)));
        AgentCheckpointMapper rows = mock(AgentCheckpointMapper.class);
        when(rows.findPayload(anyLong(), anyString())).thenAnswer(call ->
                persisted.get(call.getArgument(0) + ":" + call.getArgument(1)));
        doAnswer(call -> persisted.put(call.getArgument(0) + ":" + call.getArgument(1), call.getArgument(3)))
                .when(rows).upsert(anyLong(), anyString(), anyString(), anyString());
        doAnswer(call -> persisted.put(call.getArgument(0) + ":" + call.getArgument(1), call.getArgument(3)))
                .when(rows).upsertDue(anyLong(), anyString(), anyString(), anyString(), any());
        PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(ledger.replayBoundTo(anyLong(), anyString())).thenReturn(true);
        work = new AnalysisWorkService(media, rows, json, transactions, clock, null, ledger);
    }

    @Test
    void aMessageWhoseReplayBindingWasReleasedCannotBeClaimed() {
        AnalysisTaskMsg original = message(AnalysisTaskMsg.START_ANALYSIS);
        work.admit(original, () -> false, () -> {});
        var execution = work.claim(original, () -> {});
        work.fail(execution, true, false, attempts -> { });

        AnalysisTaskMsg replay = message(AnalysisTaskMsg.START_ANALYSIS);
        replay.setFailedTaskId(11L);
        replay.setPriorAdmissionId(original.getAdmissionId());
        assertEquals(AnalysisWorkService.Admission.CREATED,
                work.admit(replay, () -> false, () -> { }));
        when(ledger.replayBoundTo(anyLong(), anyString())).thenReturn(false);

        assertThrows(FixedMaterialStore.AuthorizationRejectedException.class,
                () -> work.claim(replay, () -> { }));
    }

    @Test
    void eachExecutionGenerationConsumesOneAttemptAndTheThirdCanComplete() {
        AnalysisTaskMsg message = message(AnalysisTaskMsg.START_ANALYSIS);
        work.admit(message, () -> false, () -> {});
        assertEquals(1, claimAndFail(message));
        assertEquals(2, claimAndFail(message));
        var third = work.claim(message, () -> {});
        assertEquals(3, work.current(7L, "goal", AnalysisMode.GENERAL).attempts);
        work.bindInput(third, "fingerprint");
        work.completeWithSummary(third, () -> 1L);

        assertEquals(TaskStage.COMPLETED, work.current(7L, "goal", AnalysisMode.GENERAL).stage);
        assertNotNull(work.reportCompletionId(7L, "goal", AnalysisMode.GENERAL));
    }

    @Test
    void thirdAttemptThatStoppedWithoutCompletionOnlyConvergesTheTerminalFacts() {
        AnalysisTaskMsg message = message(AnalysisTaskMsg.START_ANALYSIS);
        work.admit(message, () -> false, () -> {});
        claimAndFail(message);
        claimAndFail(message);
        work.claim(message, () -> {});
        clock.advance(Duration.ofSeconds(121));

        assertThrows(AnalysisWorkService.AttemptsExhaustedException.class,
                () -> work.claim(message, () -> {}));
        var converged = work.convergeExhausted(message, current -> { });

        assertNotNull(converged);
        assertEquals("ANALYSIS_ATTEMPTS_EXHAUSTED", converged.reason());
        assertEquals(TaskStage.DEAD_LETTERED, work.current(7L, "goal", AnalysisMode.GENERAL).stage);
    }

    @Test
    void recoveryDeadlineConvergesWithoutFurtherDelivery() {
        AnalysisTaskMsg message = message(AnalysisTaskMsg.START_ANALYSIS);
        work.admit(message, () -> false, () -> {});
        work.claim(message, () -> {});
        clock.advance(Duration.ofHours(6).plusSeconds(1));

        AtomicReference<String> recorded = new AtomicReference<>();
        var converged = work.convergeDue(7L, AnalysisWorkService.key("goal", AnalysisMode.GENERAL),
                current -> recorded.set(current.terminalReason));

        assertNotNull(converged);
        assertEquals("ANALYSIS_RECOVERY_EXPIRED", recorded.get());
        assertEquals(TaskStage.DEAD_LETTERED, work.current(7L, "goal", AnalysisMode.GENERAL).stage);
    }

    @Test
    void consecutiveReplaysInheritPlanAndCriticWritersAndTheOriginalRevision() {
        AnalysisTaskMsg first = message(AnalysisTaskMsg.REVISE_ANALYSIS);
        work.admit(first, () -> false, () -> {});
        var executionA = work.claim(first, () -> {});
        work.bindInput(executionA, "fingerprint");
        work.applyRevision(executionA, ignored -> { });
        work.writeProcessStage(executionA, "goal", AnalysisMode.GENERAL, "plan", ignored -> { });
        storeSnapshot(first.getAdmissionId(), executionA.executionId(), "plan");
        work.fail(executionA, true, false, attempts -> { });

        AnalysisTaskMsg replayOne = replayMessage(first.getAdmissionId());
        work.admit(replayOne, () -> false, () -> {});
        var executionB = work.claim(replayOne, () -> {});
        work.bindInput(executionB, "fingerprint");
        work.writeProcessStage(executionB, "goal", AnalysisMode.GENERAL, "criticState", ignored -> { });
        storeSnapshot(replayOne.getAdmissionId(), executionB.executionId(), "criticState");
        work.fail(executionB, true, false, attempts -> { });

        AnalysisTaskMsg replayTwo = replayMessage(first.getAdmissionId());
        assertEquals(AnalysisWorkService.Admission.CREATED,
                work.admit(replayTwo, () -> false, () -> {}));
        var replayWork = work.current(7L, "goal", AnalysisMode.GENERAL);

        assertEquals(first.getAdmissionId(), replayWork.revisionOriginAdmissionId);
        assertTrue(replayWork.revisionApplied);
        assertEquals(first.getAdmissionId(), replayWork.stageRefs.get("plan").admissionId());
        assertEquals(executionA.executionId(), replayWork.stageRefs.get("plan").executionId());
        assertEquals(replayOne.getAdmissionId(), replayWork.stageRefs.get("criticState").admissionId());
        assertEquals(executionB.executionId(), replayWork.stageRefs.get("criticState").executionId());
    }

    private int claimAndFail(AnalysisTaskMsg message) {
        var execution = work.claim(message, () -> {});
        work.fail(execution, false, false, attempts -> { });
        return work.current(7L, "goal", AnalysisMode.GENERAL).attempts;
    }

    private void storeSnapshot(String admissionId, String executionId, String phase) {
        String digest = AnalysisTaskKeys.goalDigest("goal", AnalysisMode.GENERAL);
        persisted.put("7:process:" + digest + ":" + phase, """
                {"admissionId":"%s","executionId":"%s","inputFingerprint":"fingerprint","value":{}}
                """.formatted(admissionId, executionId));
    }

    private AnalysisTaskMsg replayMessage(String priorAdmissionId) {
        AnalysisTaskMsg message = message(AnalysisTaskMsg.REVISE_ANALYSIS);
        message.setFailedTaskId(11L);
        message.setPriorAdmissionId(priorAdmissionId);
        return message;
    }

    private MediaFile mediaRow(Long id) {
        MediaFile row = new MediaFile();
        row.setId(id);
        row.setUserId(1L);
        row.setFixedMaterialsFingerprint("fingerprint");
        return row;
    }

    private AnalysisTaskMsg message(String action) {
        return new AnalysisTaskMsg(7L, action, "media-7", "goal", AnalysisMode.GENERAL.name());
    }
}
