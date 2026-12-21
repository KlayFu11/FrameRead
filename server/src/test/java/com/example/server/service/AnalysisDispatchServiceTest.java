package com.example.server.service;

import com.example.server.dto.AgentFeedback;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.AgentCheckpointMapper;
import com.example.server.mapper.MediaFileMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RRateLimiter;
import org.redisson.api.RedissonClient;
import org.springframework.messaging.Message;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AnalysisDispatchServiceTest {
    private final RocketMQTemplate mq = mock(RocketMQTemplate.class);
    private final MediaService media = mock(MediaService.class);
    private final AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
    private final AiService ai = mock(AiService.class);
    private final RRateLimiter limiter = mock(RRateLimiter.class);
    private final FailedAnalysisTaskLedger ledger = mock(FailedAnalysisTaskLedger.class);
    private AnalysisWorkService work;
    private AnalysisDispatchService dispatch;

    @BeforeEach
    void setup() {
        var mapper = mock(MediaFileMapper.class);
        when(mapper.lockById(anyLong())).thenAnswer(call -> mediaRow(call.getArgument(0)));
        when(media.exists(anyLong())).thenReturn(true);
        var rows = mock(AgentCheckpointMapper.class);
        Map<String, String> persisted = new HashMap<>();
        when(rows.findPayload(anyLong(), anyString())).thenAnswer(call ->
                persisted.get(call.getArgument(0) + ":" + call.getArgument(1)));
        doAnswer(call -> persisted.put(call.getArgument(0) + ":" + call.getArgument(1), call.getArgument(3)))
                .when(rows).upsert(anyLong(), anyString(), anyString(), anyString());
        doAnswer(call -> persisted.put(call.getArgument(0) + ":" + call.getArgument(1), call.getArgument(3)))
                .when(rows).upsertDue(anyLong(), anyString(), anyString(), anyString(), any());
        var transactions = mock(PlatformTransactionManager.class);
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        work = new AnalysisWorkService(mapper, rows, new ObjectMapper(), transactions);
        var redisson = mock(RedissonClient.class);
        when(redisson.getRateLimiter(anyString())).thenReturn(limiter);
        when(limiter.tryAcquire()).thenReturn(true);
        dispatch = new AnalysisDispatchService(ai, media, mq, redisson,
                mock(TaskEventService.class), work, checkpoints, ledger, "analysis");
    }

    @Test
    void unknownSendIsPersistedAndRepeatedSubmitDoesNotSendAgain() {
        when(mq.syncSend(eq("analysis"), any(Message.class), eq(3_000L)))
                .thenThrow(new IllegalStateException("lost producer reply"));
        assertEquals(AnalysisDispatchService.SubmissionResult.UNKNOWN, dispatch.submit(mediaRow(7L), "goal", null));
        assertEquals(AnalysisDispatchService.SubmissionResult.UNKNOWN, dispatch.submit(mediaRow(7L), "goal", null));
        assertTrue(work.current(7L, "goal", AnalysisMode.GENERAL).pending());
        verify(mq).syncSend(eq("analysis"), any(Message.class), eq(3_000L));
    }

    @Test
    void consumerClaimBeforeProducerConfirmationKeepsProcessing() {
        when(mq.syncSend(eq("analysis"), any(Message.class), eq(3_000L))).thenAnswer(call -> {
            Message<?> envelope = call.getArgument(1);
            var message = (AnalysisTaskMsg) envelope.getPayload();
            assertNotNull(work.claim(message, () -> {}));
            throw new IllegalStateException("lost producer reply");
        });
        assertEquals(AnalysisDispatchService.SubmissionResult.ACCEPTED, dispatch.submit(mediaRow(7L), "goal", null));
        assertTrue(work.current(7L, "goal", AnalysisMode.GENERAL).claimed);
        assertEquals(AnalysisDispatchService.SubmissionResult.DUPLICATE, dispatch.submit(mediaRow(7L), "goal", null));
    }

    @Test
    void confirmedWorkIsIndependentByMediaAndMode() {
        var sent = new SendResult();
        sent.setSendStatus(SendStatus.SEND_OK);
        when(mq.syncSend(eq("analysis"), any(Message.class), eq(3_000L))).thenReturn(sent);
        assertEquals(AnalysisDispatchService.SubmissionResult.ACCEPTED, dispatch.submit(mediaRow(7L), "goal", null));
        assertEquals(AnalysisDispatchService.SubmissionResult.ACCEPTED, dispatch.submit(mediaRow(8L), "goal", null));
        assertEquals(AnalysisDispatchService.SubmissionResult.ACCEPTED,
                dispatch.submit(mediaRow(7L), "goal", null, AnalysisMode.REVIEW));
        assertEquals(AnalysisDispatchService.SubmissionResult.DUPLICATE, dispatch.submit(mediaRow(7L), "goal", null));
        verify(mq, times(3)).syncSend(eq("analysis"), any(Message.class), eq(3_000L));
    }

    @Test
    void deletedMediaCannotSubmit() {
        when(media.requireOwnedMedia(7L, 1L)).thenThrow(new java.util.NoSuchElementException("deleted"));
        assertThrows(java.util.NoSuchElementException.class, () -> dispatch.submit(mediaRow(7L), "goal", null));
        verifyNoInteractions(mq);
    }

    private MediaFile mediaRow(Long id) {
        var row = new MediaFile();
        row.setId(id);
        row.setUserId(1L);
        row.setFixedMaterialsFingerprint("fingerprint");
        return row;
    }

    @Test
    void replayAdmissionBindsTheLedgerAndPreservesTheOriginalAction() {
        var first = new AnalysisTaskMsg(7L, AnalysisTaskMsg.START_ANALYSIS, "media-7", "goal",
                AnalysisMode.GENERAL.name());
        work.admit(first, () -> false, () -> {});
        var execution = work.claim(first, () -> {});
        work.fail(execution, true, false, attempts -> {});
        when(ledger.bindReplay(eq(4L), anyString())).thenReturn(true);
        var sent = new SendResult();
        sent.setSendStatus(SendStatus.SEND_OK);
        when(mq.syncSend(eq("analysis"), any(Message.class), eq(3_000L))).thenReturn(sent);

        assertEquals(AnalysisDispatchService.SubmissionResult.ACCEPTED,
                dispatch.dispatchReplay(mediaRow(7L), "goal", AnalysisMode.GENERAL,
                        AnalysisTaskMsg.START_ANALYSIS, 4L, first.getAdmissionId()));

        verify(ledger).bindReplay(eq(4L), anyString());
        var replay = work.current(7L, "goal", AnalysisMode.GENERAL);
        assertEquals(4L, replay.failedTaskId);
        assertEquals(first.getAdmissionId(), replay.priorAdmissionId);
        assertEquals(AnalysisTaskMsg.START_ANALYSIS, replay.action);
    }

    @Test
    void concurrentReplayBindingLossAbortsAdmissionWithoutDispatch() {
        var first = new AnalysisTaskMsg(7L, AnalysisTaskMsg.START_ANALYSIS, "media-7", "goal",
                AnalysisMode.GENERAL.name());
        work.admit(first, () -> false, () -> {});
        var execution = work.claim(first, () -> {});
        work.fail(execution, true, false, attempts -> {});
        when(ledger.bindReplay(eq(4L), anyString())).thenReturn(false);

        assertThrows(com.example.server.exception.BusinessException.class,
                () -> dispatch.dispatchReplay(mediaRow(7L), "goal", AnalysisMode.GENERAL,
                        AnalysisTaskMsg.START_ANALYSIS, 4L, first.getAdmissionId()));

        verify(mq, never()).syncSend(anyString(), any(Message.class), anyLong());
        assertEquals(com.example.server.dto.TaskStage.DEAD_LETTERED,
                work.current(7L, "goal", AnalysisMode.GENERAL).stage);
    }

    @Test
    void staleReportIdentityRejectsRevisionBeforeStagingAndDispatch() {
        var accepted = new SendResult();
        accepted.setSendStatus(SendStatus.SEND_OK);
        AnalysisTaskMsg[] sent = new AnalysisTaskMsg[1];
        when(mq.syncSend(eq("analysis"), any(Message.class), eq(3_000L))).thenAnswer(call -> {
            sent[0] = (AnalysisTaskMsg) ((Message<?>) call.getArgument(1)).getPayload();
            return accepted;
        });
        assertEquals(AnalysisDispatchService.SubmissionResult.ACCEPTED,
                dispatch.submit(mediaRow(7L), "goal", null, AnalysisMode.GENERAL));
        var execution = work.claim(sent[0], () -> {});
        work.bindInput(execution, "fingerprint");
        work.completeWithSummary(execution, () -> 1L);
        String completed = work.reportCompletionId(7L, "goal", AnalysisMode.GENERAL);
        assertNotNull(completed);
        var feedback = new AgentFeedback(7L, "goal", "GENERAL", null,
                null, null, null, List.of("task"), null, null, null);

        var error = assertThrows(com.example.server.exception.BusinessException.class,
                () -> dispatch.submit(mediaRow(7L), "goal", feedback, AnalysisMode.GENERAL, "stale"));
        assertEquals("REPORT_CHANGED", error.reason());
        verify(mq, times(1)).syncSend(eq("analysis"), any(Message.class), eq(3_000L));
        verify(ai, never()).stageRevision(any(), any(), anyString());

        assertEquals(AnalysisDispatchService.SubmissionResult.ACCEPTED,
                dispatch.submit(mediaRow(7L), "goal", feedback, AnalysisMode.GENERAL, completed));
        verify(ai).stageRevision(eq(feedback), eq(AnalysisMode.GENERAL), anyString());
    }

    @Test
    void legacyReportWithoutMaterialsTriggersPrecheckAndRejectsNewGenerationWithConflict() {
        MediaFile callerRow = new MediaFile();
        callerRow.setId(9L);
        callerRow.setUserId(1L);
        MediaFile ownedLegacy = new MediaFile();
        ownedLegacy.setId(9L);
        ownedLegacy.setUserId(1L);
        ownedLegacy.setAiSummary("saved historical report");
        when(media.requireOwnedMedia(9L, 1L)).thenReturn(ownedLegacy);
        when(checkpoints.loadContext(9L)).thenReturn(null);
        when(ai.requireMaterialContext(9L)).thenThrow(new com.example.server.exception.BusinessException(
                com.example.server.common.ErrorCode.CONFLICT,
                "原始材料不可恢复，请重新导入视频；已有报告仍可读取和导出",
                "SOURCE_CONTEXT_UNAVAILABLE"));

        var error = assertThrows(com.example.server.exception.BusinessException.class,
                () -> dispatch.submit(callerRow, "new goal", null, AnalysisMode.GENERAL));

        assertEquals(com.example.server.common.ErrorCode.CONFLICT, error.errorCode());
        assertEquals("SOURCE_CONTEXT_UNAVAILABLE", error.reason());
        verify(ai).requireMaterialContext(9L);
        verifyNoInteractions(mq);
    }

    @Test
    void corruptFixedFramesRejectGenerationAndRevisionBeforeQuotaStagingOrAdmission() {
        var feedback = new AgentFeedback(7L, "goal", "GENERAL", null,
                null, null, null, List.of("task"), null, null, null);
        var conflict = new com.example.server.exception.BusinessException(
                com.example.server.common.ErrorCode.CONFLICT, "SOURCE_CONTEXT_UNAVAILABLE");
        when(ai.requireMaterialContext(7L)).thenThrow(conflict);

        assertSame(conflict, assertThrows(com.example.server.exception.BusinessException.class,
                () -> dispatch.submit(mediaRow(7L), "goal", null, AnalysisMode.GENERAL)));
        assertSame(conflict, assertThrows(com.example.server.exception.BusinessException.class,
                () -> dispatch.submit(mediaRow(7L), "goal", feedback, AnalysisMode.GENERAL)));
        verifyNoInteractions(limiter, mq);
        verify(ai, never()).stageRevision(any(), any(), anyString());
        assertNull(work.current(7L, "goal", AnalysisMode.GENERAL));
    }
}
