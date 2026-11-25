package com.example.server.service;

import com.example.server.dto.*;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AnalysisStatusServiceTest {
    @Test
    void pendingRevisionTakesPriorityAndExpiryRestoresPreviousReport() {
        var checkpoints = mock(AgentCheckpointService.class);
        var workService = mock(AnalysisWorkService.class);
        var work = new AnalysisWorkService.Work();
        work.stage = TaskStage.DISPATCH_PENDING;
        work.firstClaimUntil = 300_000L;
        work.version = 3;
        when(workService.current(7L, "goal", AnalysisMode.LEARNING)).thenReturn(work);
        AgentState previous = new AgentState("goal", null,
                new AnalysisResult("old", List.of("old report"), List.of(), List.of(), List.of()), null, 1);
        when(checkpoints.loadResult(7L, "goal", AnalysisMode.LEARNING)).thenReturn(previous);
        var service = new AnalysisStatusService(checkpoints, workService);

        var pending = service.current(7L, "goal", AnalysisMode.LEARNING);
        assertEquals(TaskStatus.State.QUEUED, pending.state());
        assertEquals(TaskStage.DISPATCH_PENDING, pending.stage());
        assertEquals("1970-01-01T00:05:00Z", pending.dispatchDeadline());
        assertNull(pending.result());
        verifyNoInteractions(checkpoints);

        when(workService.now()).thenReturn(300_000L);
        var expired = service.current(7L, "goal", AnalysisMode.LEARNING);
        assertEquals(TaskStatus.State.COMPLETED, expired.state());
        assertEquals("ANALYSIS_DISPATCH_EXPIRED", expired.reason());
        assertTrue(expired.result().contains("old report"));
        assertTrue(expired.version() > pending.version());
    }

    @Test
    void claimedWorkWithoutALeaseProjectsQueueWithRecoveryDeadline() {
        var checkpoints = mock(AgentCheckpointService.class);
        var workService = mock(AnalysisWorkService.class);
        var work = new AnalysisWorkService.Work();
        work.stage = TaskStage.CRITIC_STARTED;
        work.claimed = true;
        work.leaseUntil = 1_000L;
        work.recoverUntil = 3_000L;
        work.version = 3;
        when(workService.current(7L, "goal", AnalysisMode.GENERAL)).thenReturn(work);
        when(workService.now()).thenReturn(1_500L);
        var service = new AnalysisStatusService(checkpoints, workService);

        var status = service.current(7L, "goal", AnalysisMode.GENERAL);

        assertEquals(TaskStatus.State.QUEUED, status.state());
        assertEquals(TaskStage.RETRYING, status.stage());
        assertEquals("1970-01-01T00:00:03Z", status.recoveryDeadline());
        assertEquals(7L, status.version());
    }

    @Test
    void activeLeaseExposesProcessingAndRecoveryDeadline() {
        var checkpoints = mock(AgentCheckpointService.class);
        var workService = mock(AnalysisWorkService.class);
        var work = new AnalysisWorkService.Work();
        work.stage = TaskStage.EXECUTOR_STARTED;
        work.claimed = true;
        work.leaseUntil = 2_000L;
        work.recoverUntil = 3_000L;
        work.version = 3;
        when(workService.current(7L, "goal", AnalysisMode.GENERAL)).thenReturn(work);
        when(workService.now()).thenReturn(1_500L);
        var service = new AnalysisStatusService(checkpoints, workService);

        var status = service.current(7L, "goal", AnalysisMode.GENERAL);

        assertEquals(TaskStatus.State.PROCESSING, status.state());
        assertEquals("1970-01-01T00:00:03Z", status.recoveryDeadline());
        assertNull(status.dispatchDeadline());
    }

    @Test
    void terminatedWorkKeepsTheOldReportReadableWithStableRecoveryReason() {
        var checkpoints = mock(AgentCheckpointService.class);
        var workService = mock(AnalysisWorkService.class);
        var work = new AnalysisWorkService.Work();
        work.stage = TaskStage.DEAD_LETTERED;
        work.claimed = true;
        work.recoverUntil = 1_000L;
        work.terminalReason = "ANALYSIS_RECOVERY_EXPIRED";
        work.completionId = "report-1";
        work.version = 3;
        when(workService.current(7L, "goal", AnalysisMode.GENERAL)).thenReturn(work);
        when(workService.now()).thenReturn(2_000L);
        when(checkpoints.loadResult(7L, "goal", AnalysisMode.GENERAL)).thenReturn(new AgentState("goal", null,
                new AnalysisResult("old", List.of("old report"), List.of(), List.of(), List.of()), null, 1));
        var service = new AnalysisStatusService(checkpoints, workService);

        var status = service.current(7L, "goal", AnalysisMode.GENERAL);

        assertEquals(TaskStatus.State.COMPLETED, status.state());
        assertEquals("ANALYSIS_RECOVERY_EXPIRED", status.reason());
        assertEquals("report-1", status.completionId());
        assertTrue(status.result().contains("old report"));
        assertEquals(8L, status.version());
    }

    @Test
    void completedReportExposesTheCommittedCompletionIdentity() {
        var checkpoints = mock(AgentCheckpointService.class);
        var workService = mock(AnalysisWorkService.class);
        var work = new AnalysisWorkService.Work();
        work.stage = TaskStage.COMPLETED;
        work.claimed = true;
        work.completionId = "report-1";
        work.version = 2;
        when(workService.current(7L, "goal", AnalysisMode.GENERAL)).thenReturn(work);
        when(checkpoints.loadResult(7L, "goal", AnalysisMode.GENERAL)).thenReturn(new AgentState("goal", null,
                new AnalysisResult("report", List.of("done"), List.of(), List.of(), List.of()), null, 1));
        var service = new AnalysisStatusService(checkpoints, workService);

        var status = service.current(7L, "goal", AnalysisMode.GENERAL);

        assertEquals(TaskStatus.State.COMPLETED, status.state());
        assertEquals("report-1", status.completionId());
        assertEquals(4L, status.version());
    }
}
