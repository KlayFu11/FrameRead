package com.example.server.service;

import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.dto.TaskStage;
import com.example.server.entity.FailedAnalysisTask;
import com.example.server.entity.MediaFile;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class FailureNotificationServiceTest {

    private static final String ADMISSION = "d1d8b6ec-c8f8-46a1-8e2f-c40645307430";

    private final FailedAnalysisTaskLedger ledger = mock(FailedAnalysisTaskLedger.class);
    private final AnalysisWorkService work = mock(AnalysisWorkService.class);
    private final MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
    private final RocketMQTemplate mq = mock(RocketMQTemplate.class);
    private final FailureNotificationService service =
            new FailureNotificationService(ledger, work, lifecycle, mq, "dead");

    @Test
    void confirmedFailureTopicDeliversThenMarksOnlyTheClaimedNotification() {
        FailedAnalysisTask task = pendingTask();
        when(lifecycle.isActive(7L)).thenReturn(true);
        when(ledger.claimNotification(eq(4L), any(), any())).thenReturn(true);
        when(work.current(7L, "原目标", AnalysisMode.REVIEW)).thenReturn(currentWork(TaskStage.DEAD_LETTERED));
        when(mq.syncSend(eq("dead"), any(AnalysisTaskMsg.class))).thenReturn(sendOk());

        service.publish(task);

        verify(ledger).markNotified(eq(4L), any());
        verify(ledger, never()).markNotifyRetry(anyLong(), any(), anyString());
    }

    @Test
    void unconfirmedSendKeepsAPendingRetryWithDiagnostics() {
        FailedAnalysisTask task = pendingTask();
        when(lifecycle.isActive(7L)).thenReturn(true);
        when(ledger.claimNotification(eq(4L), any(), any())).thenReturn(true);
        when(work.current(7L, "原目标", AnalysisMode.REVIEW)).thenReturn(currentWork(TaskStage.DEAD_LETTERED));
        when(mq.syncSend(eq("dead"), any(AnalysisTaskMsg.class)))
                .thenThrow(new IllegalStateException("broker unavailable"));

        service.publish(task);

        verify(ledger).markNotifyRetry(eq(4L), any(), eq("IllegalStateException"));
        verify(ledger, never()).markNotified(anyLong(), any());
    }

    @Test
    void anAlreadyClaimedNotificationIsNotSentTwice() {
        FailedAnalysisTask task = pendingTask();
        when(lifecycle.isActive(7L)).thenReturn(true);
        when(ledger.claimNotification(eq(4L), any(), any())).thenReturn(false);

        service.publish(task);

        verifyNoInteractions(mq);
        verify(ledger, never()).markNotified(anyLong(), any());
    }

    @Test
    void exhaustedRetriesKeepTheLastConfirmationDiagnostic() {
        FailedAnalysisTask task = pendingTask();
        task.setNotifyAttempts(FailedAnalysisTaskLedger.MAX_NOTIFY_ATTEMPTS - 1);
        when(lifecycle.isActive(7L)).thenReturn(true);
        when(ledger.claimNotification(eq(4L), any(), any())).thenReturn(true);
        when(work.current(7L, "原目标", AnalysisMode.REVIEW)).thenReturn(currentWork(TaskStage.DEAD_LETTERED));
        when(mq.syncSend(eq("dead"), any(AnalysisTaskMsg.class)))
                .thenThrow(new IllegalStateException("broker unavailable"));

        service.publish(task);

        verify(ledger).endNotification(eq(4L), eq(FailedAnalysisTaskLedger.NOTIFY_EXHAUSTED),
                eq("IllegalStateException"));
    }

    @Test
    void replacedWorkEndsThePendingNotificationWithoutSending() {
        FailedAnalysisTask task = pendingTask();
        when(lifecycle.isActive(7L)).thenReturn(true);
        when(work.current(7L, "原目标", AnalysisMode.REVIEW)).thenReturn(currentWork(TaskStage.RETRYING));

        service.publish(task);

        verify(ledger).endNotification(4L, FailedAnalysisTaskLedger.NOTIFY_INVALID,
                "WORK_REPLACED");
        verifyNoInteractions(mq);
        verify(ledger, never()).claimNotification(anyLong(), any(), any());
    }

    @Test
    void deletedMediaEndsThePendingNotificationWithoutClaiming() {
        FailedAnalysisTask task = pendingTask();
        when(lifecycle.isActive(7L)).thenReturn(false);

        service.publish(task);

        verify(ledger).endNotification(4L, FailedAnalysisTaskLedger.NOTIFY_INVALID,
                "MEDIA_UNAVAILABLE");
        verifyNoInteractions(mq);
    }

    @Test
    void redeliveryLooksUpOnlyTheMatchingAdmission() {
        FailedAnalysisTask task = pendingTask();
        when(ledger.findLatestForAdmission(7L, ADMISSION)).thenReturn(task);
        when(lifecycle.isActive(7L)).thenReturn(false);

        service.publishFor(replayMessage());

        verify(ledger).findLatestForAdmission(7L, ADMISSION);
        verify(ledger).endNotification(4L, FailedAnalysisTaskLedger.NOTIFY_INVALID,
                "MEDIA_UNAVAILABLE");
    }

    private AnalysisTaskMsg replayMessage() {
        var message = new com.example.server.dto.AnalysisTaskMsg(7L, com.example.server.dto.AnalysisTaskMsg.REVISE_ANALYSIS,
                "hash", "原目标", AnalysisMode.REVIEW.name());
        message.setAdmissionId(ADMISSION);
        return message;
    }

    private FailedAnalysisTask pendingTask() {
        FailedAnalysisTask task = new FailedAnalysisTask();
        task.setId(4L);
        task.setMediaId(7L);
        task.setAction(com.example.server.dto.AnalysisTaskMsg.REVISE_ANALYSIS);
        task.setMode("REVIEW");
        task.setUserGoal("原目标");
        task.setAdmissionId(ADMISSION);
        task.setStatus(FailedAnalysisTaskLedger.STATUS_FAILED);
        task.setNotifyStatus(FailedAnalysisTaskLedger.NOTIFY_PENDING);
        task.setNotifyAttempts(0);
        task.setNotifyNextAt(LocalDateTime.now());
        return task;
    }

    private AnalysisWorkService.Work currentWork(TaskStage stage) {
        var current = new AnalysisWorkService.Work();
        current.admissionId = ADMISSION;
        current.stage = stage;
        return current;
    }

    private SendResult sendOk() {
        SendResult result = new SendResult();
        result.setSendStatus(SendStatus.SEND_OK);
        return result;
    }
}
