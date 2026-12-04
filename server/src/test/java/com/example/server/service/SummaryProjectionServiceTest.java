package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisResult;
import com.example.server.dto.TaskStage;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.AgentCheckpointMapper;
import com.example.server.mapper.MediaFileMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SummaryProjectionServiceTest {

    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final TransactionStatus transaction = mock(TransactionStatus.class);
    private final MediaFileMapper media = mock(MediaFileMapper.class);
    private final AgentCheckpointMapper checkpoints = mock(AgentCheckpointMapper.class);
    private final ObjectMapper json = new ObjectMapper();
    private final MediaService mediaService = mock(MediaService.class);
    private final MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
    private final AnalysisWorkService work = mock(AnalysisWorkService.class);
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-24T03:00:00Z"), ZoneOffset.UTC);

    SummaryProjectionServiceTest() {
        when(transactions.getTransaction(any())).thenReturn(transaction);
        when(lifecycle.lockActive(7L)).thenAnswer(invocation -> row(7L, 4L, 4L, null, 0));
        when(media.lockById(7L)).thenAnswer(invocation -> row(7L, 4L, 4L, 5L, 0));
        AnalysisWorkService.Work completed = new AnalysisWorkService.Work();
        completed.goal = "goal";
        completed.stage = TaskStage.COMPLETED;
        completed.completionSequence = 5L;
        when(work.load(anyLong(), anyString())).thenReturn(completed);
    }

    @Test
    void recordsAndImmediatelyAppliesTheNextSummarySequence() {
        when(lifecycle.lockActive(7L)).thenReturn(row(7L, 4L, 4L, 5L, 0));
        when(media.recordSummaryPending(eq(7L), eq(5L), anyString(), any()))
                .thenReturn(1);
        AgentState state = new AgentState("goal", null,
                new AnalysisResult("title", java.util.List.of("conclusion"), java.util.List.of(),
                        java.util.List.of(), java.util.List.of()), null, 1);
        try {
            when(checkpoints.findPayload(eq(7L), contains(":result"))).thenReturn(json.writeValueAsString(state));
        } catch (Exception error) {
            throw new AssertionError(error);
        }
        when(media.applySummary(eq(7L), eq(5L), anyString())).thenReturn(1);

        SummaryProjectionService service = service();
        long sequence = service.recordPending(
                new FixedMaterialStore.Execution(7L, "work:v2:GENERAL:hash", "admission", "exec", Long.MAX_VALUE));

        assertEquals(5L, sequence);
        verify(media).recordSummaryPending(eq(7L), eq(5L), eq("work:v2:GENERAL:hash"), any());
        verify(media).applySummary(eq(7L), eq(5L), contains("title"));
        verify(mediaService).invalidateUserList(any());
    }

    @Test
    void staleSequenceCannotOverwriteANewerPendingCandidate() {
        when(lifecycle.lockActive(7L)).thenReturn(row(7L, 6L, 5L, 6L, 0));
        when(media.applySummary(anyLong(), anyLong(), anyString())).thenReturn(1);
        SummaryProjectionService service = service();
        service.syncOne(7L, 5L);

        verify(media, never()).applySummary(anyLong(), anyLong(), anyString());
    }

    @Test
    void supersededCompletionRemovesItsCandidateFromTheRetrySchedule() {
        when(lifecycle.lockActive(7L)).thenReturn(row(7L, 6L, 5L, 6L, 0));

        service().syncOne(7L, 6L);

        verify(media).invalidateSummaryPending(7L, "work:v2:GENERAL:hash", "WORK_REPLACED");
        verify(media, never()).applySummary(anyLong(), anyLong(), anyString());
    }

    @Test
    void retryAtTheBoundLeavesTheCandidateForDiagnosisWithoutAnotherSchedule() {
        when(lifecycle.lockActive(7L)).thenReturn(row(7L, 8L, 8L, 5L, 7));
        when(media.lockById(7L)).thenReturn(row(7L, 8L, 8L, 5L, 7));
        AgentState state = new AgentState("goal", null,
                new AnalysisResult("title", java.util.List.of("conclusion"), java.util.List.of(),
                        java.util.List.of(), java.util.List.of()), null, 1);
        try {
            when(checkpoints.findPayload(eq(7L), contains(":result"))).thenReturn(json.writeValueAsString(state));
        } catch (Exception error) {
            throw new AssertionError(error);
        }
        when(media.applySummary(eq(7L), eq(5L), anyString()))
                .thenThrow(new IllegalStateException("summary database unavailable"));

        service().syncOne(7L, 5L);

        verify(media).markSummaryRetry(eq(7L), eq(5L), isNull(), contains("SUMMARY_PROJECTION_FAILED"), eq(8));
    }

    @Test
    void terminalNonCompletedWorkInvalidatesPendingCandidateInsteadOfHotLooping() {
        when(lifecycle.lockActive(7L)).thenReturn(row(7L, 5L, 4L, 5L, 0));
        AnalysisWorkService.Work failed = new AnalysisWorkService.Work();
        failed.goal = "goal";
        failed.stage = TaskStage.DEAD_LETTERED;
        failed.completionSequence = 5L;
        when(work.load(anyLong(), anyString())).thenReturn(failed);

        service().syncOne(7L, 5L);

        verify(media).invalidateSummaryPending(7L, "work:v2:GENERAL:hash", "SUMMARY_WORK_NOT_COMPLETED");
        verify(media, never()).applySummary(anyLong(), anyLong(), anyString());
    }

    @Test
    void activeRevisionWorkSchedulesBackoffRetryInsteadOfStarvingScanBatch() {
        when(lifecycle.lockActive(7L)).thenReturn(row(7L, 5L, 4L, 5L, 0));
        when(media.lockById(7L)).thenReturn(row(7L, 5L, 4L, 5L, 0));
        AnalysisWorkService.Work revising = new AnalysisWorkService.Work();
        revising.goal = "goal";
        revising.stage = TaskStage.DISPATCH_PENDING;
        revising.completionSequence = 5L;
        when(work.load(anyLong(), anyString())).thenReturn(revising);

        service().syncOne(7L, 5L);

        verify(media).markSummaryRetry(eq(7L), eq(5L), notNull(), contains("SUMMARY_PROJECTION_FAILED"), eq(8));
        verify(media, never()).applySummary(anyLong(), anyLong(), anyString());
    }

    private SummaryProjectionService service() {
        return new SummaryProjectionService(media, checkpoints, json, mediaService, lifecycle, work,
                transactions, clock, 32);
    }

    private MediaFile row(Long id, long sequence, long applied, Long pending, int attempts) {
        MediaFile row = new MediaFile();
        row.setId(id);
        row.setUserId(3L);
        row.setAnalysisSummarySequence(sequence);
        row.setAnalysisSummaryAppliedSequence(applied);
        row.setAnalysisSummaryPendingSequence(pending);
        row.setAnalysisSummaryPendingPayload(pending == null ? null : "# result");
        row.setAnalysisSummaryPendingScope(pending == null ? null : "work:v2:GENERAL:hash");
        row.setAnalysisSummaryAttempts(attempts);
        return row;
    }
}
