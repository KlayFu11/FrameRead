package com.example.server.service;

import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.entity.FailedAnalysisTask;
import com.example.server.entity.MediaFile;
import com.example.server.exception.BusinessException;
import com.example.server.mapper.FailedAnalysisTaskMapper;
import org.junit.jupiter.api.Test;

import java.util.NoSuchElementException;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class FailedAnalysisTaskLifecycleTest {
    private static final String ORIGINAL_ADMISSION = "d1d8b6ec-c8f8-46a1-8e2f-c40645307430";

    @Test
    void replayOfDeletedMediaDoesNotDispatchOrChangeTheLedger() {
        FailedAnalysisTaskMapper mapper = mock(FailedAnalysisTaskMapper.class);
        FailedAnalysisTask record = new FailedAnalysisTask();
        record.setId(4L);
        record.setMediaId(7L);
        record.setAction(AnalysisTaskMsg.START_ANALYSIS);
        record.setStatus("FAILED");
        when(mapper.selectById(4L)).thenReturn(record);
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        when(lifecycle.requireActive(7L)).thenThrow(new NoSuchElementException("deleted"));
        AnalysisDispatchService dispatch = mock(AnalysisDispatchService.class);
        FailedAnalysisTaskService service = new FailedAnalysisTaskService(mapper, dispatch, lifecycle);

        assertThrows(NoSuchElementException.class, () -> service.replay(4L));

        verifyNoInteractions(dispatch);
        verify(mapper, never()).markRequeued(4L);
    }

    @Test
    void uncertainReplayPreservesLedgerAndConfirmedReplayKeepsTheOriginalRevisionScope() {
        FailedAnalysisTaskMapper mapper = mock(FailedAnalysisTaskMapper.class);
        AnalysisDispatchService dispatch = mock(AnalysisDispatchService.class);
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        FailedAnalysisTaskService service = new FailedAnalysisTaskService(mapper, dispatch, lifecycle);
        FailedAnalysisTask record = replayableRecord();
        MediaFile media = new MediaFile();
        media.setId(7L);
        when(mapper.selectById(4L)).thenReturn(record);
        when(lifecycle.requireActive(7L)).thenReturn(media);
        when(dispatch.dispatchReplay(media, "原目标", AnalysisMode.REVIEW, AnalysisTaskMsg.REVISE_ANALYSIS,
                4L, ORIGINAL_ADMISSION)).thenReturn(AnalysisDispatchService.SubmissionResult.UNKNOWN,
                AnalysisDispatchService.SubmissionResult.ACCEPTED);

        assertThrows(BusinessException.class, () -> service.replay(4L));
        verify(mapper, never()).markRequeued(4L);
        service.replay(4L);
        verify(mapper).markRequeued(4L);
    }

    @Test
    void oldLedgerEntryWithoutProvenAdmissionCannotReplay() {
        FailedAnalysisTaskMapper mapper = mock(FailedAnalysisTaskMapper.class);
        AnalysisDispatchService dispatch = mock(AnalysisDispatchService.class);
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        FailedAnalysisTaskService service = new FailedAnalysisTaskService(mapper, dispatch, lifecycle);
        FailedAnalysisTask record = replayableRecord();
        record.setAdmissionId(null);
        when(mapper.selectById(4L)).thenReturn(record);

        assertThrows(BusinessException.class, () -> service.replay(4L));
        verifyNoInteractions(dispatch);
        verify(mapper, never()).markRequeued(4L);
    }

    private FailedAnalysisTask replayableRecord() {
        FailedAnalysisTask task = new FailedAnalysisTask();
        task.setId(4L);
        task.setMediaId(7L);
        task.setAction(AnalysisTaskMsg.REVISE_ANALYSIS);
        task.setMode("REVIEW");
        task.setUserGoal("原目标");
        task.setStatus("FAILED");
        task.setAdmissionId(ORIGINAL_ADMISSION);
        return task;
    }
}
