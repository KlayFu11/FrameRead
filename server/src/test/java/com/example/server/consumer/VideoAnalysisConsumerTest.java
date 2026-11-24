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
    private final RocketMQTemplate mq = mock(RocketMQTemplate.class);
    private final TaskEventService events = mock(TaskEventService.class);
    private final VideoAnalysisConsumer consumer = new VideoAnalysisConsumer(ai, work, checkpoints, mq, failed, events, "dead");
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
    void unconfirmedFailureTopicSendIsRetriedWithoutRunningAnalysisAgain() {
        when(work.claim(eq(message), any())).thenReturn(execution, null, null);
        when(work.fail(eq(execution), eq(true), eq(false), any()))
                .thenReturn(new AnalysisWorkService.Failure(1, false));
        when(work.isDeadLetterPending(message)).thenReturn(true, true, false);
        doThrow(new IllegalArgumentException("invalid model response"))
                .when(ai).asyncAnalyze(7L, "goal", AnalysisMode.GENERAL, execution);
        var confirmed = new SendResult();
        confirmed.setSendStatus(SendStatus.SEND_OK);
        when(mq.syncSend("dead", message)).thenThrow(new IllegalStateException("failure topic unavailable"))
                .thenReturn(confirmed);

        assertThrows(IllegalStateException.class, () -> consumer.onMessage(message));
        verify(work, never()).markDeadLetterPublished(message);
        consumer.onMessage(message);
        consumer.onMessage(message);

        verify(mq, times(2)).syncSend("dead", message);
        verify(work).markDeadLetterPublished(message);
        verify(work).fail(eq(execution), eq(true), eq(false), any());
        verify(work).release(execution);
        verify(ai).asyncAnalyze(7L, "goal", AnalysisMode.GENERAL, execution);
    }

    @Test
    void unknownModeIsRecordedWithoutRunningGeneral() {
        message.setMode("GENERAL_MISSPELLED");
        consumer.onMessage(message);
        verify(failed).record(eq(message), eq(0L), any());
        verify(mq).convertAndSend("dead", message);
        verifyNoInteractions(work, ai);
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
}
