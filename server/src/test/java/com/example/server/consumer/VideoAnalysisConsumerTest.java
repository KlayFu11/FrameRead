package com.example.server.consumer;

import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.service.*;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class VideoAnalysisConsumerTest {
    private final AiService ai = mock(AiService.class);
    private final AnalysisWorkService work = mock(AnalysisWorkService.class);
    private final AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
    private final FailedAnalysisTaskService failed = mock(FailedAnalysisTaskService.class);
    private final FailureNotificationService notifications = mock(FailureNotificationService.class);
    private final RocketMQTemplate mq = mock(RocketMQTemplate.class);
    private final TaskEventService events = mock(TaskEventService.class);
    private final VideoAnalysisConsumer consumer = new VideoAnalysisConsumer(ai, work, checkpoints, mq,
            failed, notifications, events, new com.fasterxml.jackson.databind.ObjectMapper(), "dead");
    private final AnalysisTaskMsg message = new AnalysisTaskMsg(7L, AnalysisTaskMsg.START_ANALYSIS, "hash", "goal", "GENERAL");
    private final FixedMaterialStore.Execution execution =
            new FixedMaterialStore.Execution(7L, "scope", "admission", "execution", Long.MAX_VALUE);

    @BeforeEach
    void setup() {
        message.setAdmissionId("admission");
        message.setProtocolVersion(2);
    }

    @Test
    void duplicateCompletionDoesNotRerunAnalysis() {
        consumer.onMessage(message);
        verifyNoInteractions(ai);
        verify(events).signalAnalysis(7L, "goal", AnalysisMode.GENERAL);
    }

    @Test
    void staleAdmissionDoesNotTouchAnalysisOrEmitCurrentStatus() {
        when(work.claim(eq(message), any())).thenThrow(new FixedMaterialStore.AuthorizationRejectedException("stale"));
        consumer.onMessage(message);
        verifyNoInteractions(ai, events, checkpoints);
    }

    @Test
    void unsupportedProtocolDoesNotAttemptToClaimWork() {
        message.setProtocolVersion(1);
        consumer.onMessage(message);
        verifyNoInteractions(work, ai, failed, mq, events, checkpoints);
    }

    @Test
    void businessFailureWritesLedgerAndSchedulesBoundedNotification() {
        when(work.claim(eq(message), any())).thenReturn(execution);
        when(work.fail(eq(execution), eq(true), eq(false), any())).thenAnswer(call -> {
            java.util.function.IntConsumer terminal = call.getArgument(3);
            terminal.accept(1);
            return new AnalysisWorkService.Failure(1, false);
        });
        when(failed.record(eq(message), eq(1L), any(), isNull())).thenReturn(11L);
        doThrow(new IllegalArgumentException("invalid model response"))
                .when(ai).asyncAnalyze(7L, "goal", AnalysisMode.GENERAL, execution);

        consumer.onMessage(message);

        verify(failed).record(eq(message), eq(1L), any(), isNull());
        verify(notifications).publishById(11L);
        verify(work).fail(eq(execution), eq(true), eq(false), any());
        verify(work).release(execution);
        verify(ai).asyncAnalyze(7L, "goal", AnalysisMode.GENERAL, execution);
    }

    @Test
    void unknownModeIsRecordedWithoutRunningGeneral() {
        message.setMode("GENERAL_MISSPELLED");
        consumer.onMessage(message);
        verify(failed).recordDiagnostic(eq(message), isNull(), eq("IllegalArgumentException"), any());
        verify(mq).convertAndSend("dead", message);
        verifyNoInteractions(work, ai);
    }

    @Test
    void undecodableMessageIsRetriedWithoutTouchingBusinessState() {
        org.apache.rocketmq.common.message.MessageExt envelope =
                new org.apache.rocketmq.common.message.MessageExt();
        envelope.setBody("{not-json".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        envelope.setMsgId("broker-msg-1");

        assertThrows(IllegalStateException.class, () -> consumer.onMessage(envelope));

        verifyNoInteractions(work, ai, failed, notifications, mq, checkpoints);
    }

    @Test
    void exhaustedDeliveryConvergesAndSignalsTheScopeWithoutRunningAnalysis() {
        when(work.claim(eq(message), any()))
                .thenThrow(new AnalysisWorkService.AttemptsExhaustedException());
        when(work.convergeExhausted(eq(message), any())).thenAnswer(call -> {
            java.util.function.Consumer<AnalysisWorkService.Work> terminal = call.getArgument(1);
            var current = new AnalysisWorkService.Work();
            current.goal = "goal";
            current.mode = AnalysisMode.GENERAL;
            current.attempts = 3;
            current.terminalReason = "ANALYSIS_ATTEMPTS_EXHAUSTED";
            terminal.accept(current);
            return new AnalysisWorkService.TerminalConvergence(current, current.terminalReason);
        });
        when(failed.record(eq(message), eq(3L), any(), isNull())).thenReturn(5L);

        consumer.onMessage(message);

        verify(failed).record(eq(message), eq(3L), any(), isNull());
        verify(notifications).publishById(5L);
        verify(events).signalAnalysis(7L, "goal", AnalysisMode.GENERAL);
        verifyNoInteractions(ai);
    }

    @Test
    void unmatchedMessageLeavesOnlyASanitizedDiagnostic() {
        when(work.claim(eq(message), any()))
                .thenThrow(new FixedMaterialStore.AuthorizationRejectedException("EXECUTION_NOT_ADMITTED"));
        when(work.belongsToCurrentAdmission(message)).thenReturn(false);

        consumer.onMessage(message);

        verify(failed).recordDiagnostic(eq(message), isNull(), eq("UnmatchedWork"),
                eq("EXECUTION_NOT_ADMITTED"));
        verifyNoInteractions(ai, mq, notifications, checkpoints);
    }

    @Test
    void downstreamExceptionAfterCompletionDoesNotWriteFailure() {
        when(work.claim(eq(message), any())).thenReturn(execution);
        when(work.completed(execution)).thenReturn(true);
        doThrow(new IllegalStateException("projection failed"))
                .when(ai).asyncAnalyze(7L, "goal", AnalysisMode.GENERAL, execution);
        consumer.onMessage(message);
        verify(work, never()).fail(any(), anyBoolean(), anyBoolean(), any());
        verifyNoInteractions(failed, mq);
    }

    @Test
    void unconfirmedCompletionRequestsRedelivery() {
        when(work.claim(eq(message), any())).thenReturn(execution);
        assertThrows(FixedMaterialStore.MaterialCoordinationException.class, () -> consumer.onMessage(message));
        verify(work).release(execution);
        verifyNoInteractions(failed);
    }

    @Test
    void wrappedMaterialCoordinationFailureRequestsRedeliveryInsteadOfDeadLettering() {
        when(work.claim(eq(message), any())).thenReturn(execution);
        doThrow(new IllegalStateException("AI analysis failed",
                new FixedMaterialStore.MaterialCoordinationException("RETRIEVAL_ACCOUNTING_UNAVAILABLE")))
                .when(ai).asyncAnalyze(7L, "goal", AnalysisMode.GENERAL, execution);

        assertThrows(FixedMaterialStore.MaterialCoordinationException.class, () -> consumer.onMessage(message));
        verify(work, never()).fail(any(), anyBoolean(), anyBoolean(), any());
        verify(work).release(execution);
        verifyNoInteractions(failed, mq);
    }

    @Test
    void revisionPrecheckVerifiesFullMaterialsBeforeApplyingRevision() {
        AnalysisTaskMsg revision = new AnalysisTaskMsg(7L, AnalysisTaskMsg.REVISE_ANALYSIS, "hash", "goal", "GENERAL");
        revision.setAdmissionId("admission");
        revision.setProtocolVersion(2);
        when(work.claim(eq(revision), any())).thenReturn(execution);
        when(work.revisionNeedsApply(execution)).thenReturn(true);
        doThrow(new com.example.server.exception.BusinessException(
                com.example.server.common.ErrorCode.CONFLICT, "视频固定材料不可用", "SOURCE_MATERIALS_UNAVAILABLE"))
                .when(ai).requireMaterialContext(7L);
        when(work.fail(eq(execution), anyBoolean(), anyBoolean(), any()))
                .thenReturn(new AnalysisWorkService.Failure(1, false));

        consumer.onMessage(revision);

        verify(ai).requireMaterialContext(7L);
        verify(ai, never()).requireInteractiveMaterialContext(anyLong());
        verify(work, never()).applyRevision(any(), any(java.util.function.Consumer.class));
        verify(work, never()).applyRevision(any(), any(Runnable.class));
        verify(checkpoints, never()).beginStagedRevision(anyLong(), any(), any(), any(), any());
        verify(checkpoints, never()).suppressLegacyResult(anyLong(), any(), any());
    }
}
