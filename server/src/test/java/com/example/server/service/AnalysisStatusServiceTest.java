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
}
