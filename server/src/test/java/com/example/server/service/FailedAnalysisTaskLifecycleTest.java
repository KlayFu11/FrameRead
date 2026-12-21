package com.example.server.service;

import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.entity.FailedAnalysisTask;
import com.example.server.entity.MediaFile;
import com.example.server.exception.BusinessException;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.NoSuchElementException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.*;

class FailedAnalysisTaskLifecycleTest {
    private static final String ORIGINAL_ADMISSION = "d1d8b6ec-c8f8-46a1-8e2f-c40645307430";

    private final FailedAnalysisTaskLedger ledger = mock(FailedAnalysisTaskLedger.class);
    private final AnalysisDispatchService dispatch = mock(AnalysisDispatchService.class);
    private final MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
    private final AnalysisWorkService work = mock(AnalysisWorkService.class);
    private final FailedAnalysisTaskService service =
            new FailedAnalysisTaskService(ledger, dispatch, lifecycle, work);

    @org.junit.jupiter.api.BeforeEach
    void runUnderMediaLockInline() {
        when(work.underMediaLock(anyLong(), any())).thenAnswer(call -> {
            java.util.function.Supplier<?> action = call.getArgument(1);
            return action.get();
        });
    }

    @Test
    void replayOfDeletedMediaDoesNotDispatchOrChangeTheLedger() {
        FailedAnalysisTask record = replayableRecord();
        when(ledger.require(4L)).thenReturn(record);
        when(lifecycle.requireActive(7L)).thenThrow(new NoSuchElementException("deleted"));

        assertThrows(NoSuchElementException.class, () -> service.replay(4L));

        verifyNoInteractions(dispatch);
        verify(ledger, never()).resetReplayBinding(anyLong(), anyString());
    }

    @Test
    void uncertainReplayPreservesLedgerAndConfirmedReplayIsAlreadyAccepted() {
        FailedAnalysisTask record = replayableRecord();
        MediaFile media = new MediaFile();
        media.setId(7L);
        when(ledger.require(4L)).thenReturn(record);
        when(lifecycle.requireActive(7L)).thenReturn(media);
        when(dispatch.dispatchReplay(media, "原目标", AnalysisMode.REVIEW, AnalysisTaskMsg.REVISE_ANALYSIS,
                4L, ORIGINAL_ADMISSION)).thenReturn(AnalysisDispatchService.SubmissionResult.UNKNOWN,
                AnalysisDispatchService.SubmissionResult.ACCEPTED);

        assertThrows(BusinessException.class, () -> service.replay(4L));
        assertDoesNotThrow(() -> service.replay(4L));
        verify(dispatch, times(2)).dispatchReplay(media, "原目标", AnalysisMode.REVIEW,
                AnalysisTaskMsg.REVISE_ANALYSIS, 4L, ORIGINAL_ADMISSION);
    }

    @Test
    void requeuedLedgerReusesAcceptedReceiptWithoutDispatch() {
        FailedAnalysisTask record = replayableRecord();
        record.setStatus(FailedAnalysisTaskLedger.STATUS_REQUEUED);
        record.setReplayAdmissionId("11111111-1111-1111-1111-111111111111");
        when(ledger.require(4L)).thenReturn(record);
        MediaFile media = new MediaFile();
        media.setId(7L);
        when(lifecycle.requireActive(7L)).thenReturn(media);

        assertDoesNotThrow(() -> service.replay(4L));

        verifyNoInteractions(dispatch);
    }

    @Test
    void pendingReplayBindingContinuesTheExistingUnconfirmedContract() {
        FailedAnalysisTask record = replayableRecord();
        record.setReplayAdmissionId("11111111-1111-1111-1111-111111111111");
        record.setReplayRequestedAt(LocalDateTime.now());
        when(ledger.require(4L)).thenReturn(record);
        MediaFile media = new MediaFile();
        media.setId(7L);
        when(lifecycle.requireActive(7L)).thenReturn(media);
        AnalysisWorkService.Work pending = new AnalysisWorkService.Work();
        pending.admissionId = record.getReplayAdmissionId();
        pending.stage = com.example.server.dto.TaskStage.DISPATCH_PENDING;
        pending.firstClaimUntil = Long.MAX_VALUE;
        when(work.now()).thenReturn(1_000L);
        when(work.current(7L, "原目标", AnalysisMode.REVIEW)).thenReturn(pending);

        var error = assertThrows(BusinessException.class, () -> service.replay(4L));

        assertEquals("ANALYSIS_DISPATCH_UNKNOWN", error.reason());
        verifyNoInteractions(dispatch);
    }

    @Test
    void replacedWorkUsesDatabaseTimeAtReplayConfirmationBoundary() {
        Clock clock = Clock.fixed(Instant.EPOCH, ZoneOffset.ofHours(-5));
        var replay = new FailedAnalysisTaskService(ledger, dispatch, lifecycle, work, clock);
        FailedAnalysisTask record = replayableRecord();
        record.setReplayAdmissionId("11111111-1111-1111-1111-111111111111");
        record.setReplayRequestedAt(LocalDateTime.of(1969, 12, 31, 19, 0));
        when(ledger.require(4L)).thenReturn(record);
        when(work.now()).thenReturn(299_999L, 300_000L);

        assertEquals("ANALYSIS_DISPATCH_UNKNOWN",
                assertThrows(BusinessException.class, () -> replay.replay(4L)).reason());
        verify(ledger, never()).resetReplayBinding(anyLong(), anyString());
        replay.replay(4L);
        verify(ledger).resetReplayBinding(4L, record.getReplayAdmissionId());
        verifyNoInteractions(dispatch);
    }

    @Test
    void neverClaimedReplayPastItsClaimWindowCanBeReplaced() {
        FailedAnalysisTask record = replayableRecord();
        record.setReplayAdmissionId("11111111-1111-1111-1111-111111111111");
        record.setReplayRequestedAt(LocalDateTime.now().minusMinutes(10));
        when(ledger.require(4L)).thenReturn(record);
        MediaFile media = new MediaFile();
        media.setId(7L);
        when(lifecycle.requireActive(7L)).thenReturn(media);
        var pending = new AnalysisWorkService.Work();
        pending.admissionId = record.getReplayAdmissionId();
        pending.stage = com.example.server.dto.TaskStage.DISPATCH_PENDING;
        pending.firstClaimUntil = 1_000L;
        pending.recoverUntil = Long.MAX_VALUE;
        when(work.now()).thenReturn(2_000L);
        when(work.current(7L, "原目标", AnalysisMode.REVIEW)).thenReturn(pending);
        when(ledger.resetReplayBinding(4L, record.getReplayAdmissionId())).thenReturn(true);
        when(dispatch.dispatchReplay(media, "原目标", AnalysisMode.REVIEW, AnalysisTaskMsg.REVISE_ANALYSIS,
                4L, ORIGINAL_ADMISSION)).thenReturn(AnalysisDispatchService.SubmissionResult.ACCEPTED);

        assertDoesNotThrow(() -> service.replay(4L));

        verify(ledger).resetReplayBinding(4L, record.getReplayAdmissionId());
        verify(dispatch).dispatchReplay(media, "原目标", AnalysisMode.REVIEW,
                AnalysisTaskMsg.REVISE_ANALYSIS, 4L, ORIGINAL_ADMISSION);
    }

    @Test
    void claimedReplayReusesItsReceiptInsteadOfStartingAnotherGeneration() {
        FailedAnalysisTask record = replayableRecord();
        record.setReplayAdmissionId("11111111-1111-1111-1111-111111111111");
        when(ledger.require(4L)).thenReturn(record);
        MediaFile media = new MediaFile();
        media.setId(7L);
        when(lifecycle.requireActive(7L)).thenReturn(media);
        var claimed = new AnalysisWorkService.Work();
        claimed.admissionId = record.getReplayAdmissionId();
        claimed.stage = com.example.server.dto.TaskStage.RETRYING;
        claimed.claimed = true;
        claimed.leaseUntil = 1_000L;
        when(work.now()).thenReturn(2_000L);
        when(work.current(7L, "原目标", AnalysisMode.REVIEW)).thenReturn(claimed);

        assertDoesNotThrow(() -> service.replay(4L));

        verifyNoInteractions(dispatch);
        verify(ledger, never()).resetReplayBinding(anyLong(), anyString());
    }

    @Test
    void oldLedgerEntryWithoutProvenAdmissionCannotReplay() {
        FailedAnalysisTask record = replayableRecord();
        record.setAdmissionId(null);
        when(ledger.require(4L)).thenReturn(record);

        assertThrows(BusinessException.class, () -> service.replay(4L));
        verifyNoInteractions(dispatch);
    }

    private FailedAnalysisTask replayableRecord() {
        FailedAnalysisTask task = new FailedAnalysisTask();
        task.setId(4L);
        task.setMediaId(7L);
        task.setAction(AnalysisTaskMsg.REVISE_ANALYSIS);
        task.setMode("REVIEW");
        task.setUserGoal("原目标");
        task.setStatus(FailedAnalysisTaskLedger.STATUS_FAILED);
        task.setAdmissionId(ORIGINAL_ADMISSION);
        return task;
    }
}
