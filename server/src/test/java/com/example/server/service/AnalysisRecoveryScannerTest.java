package com.example.server.service;

import com.example.server.dto.TaskStage;
import com.example.server.mapper.AgentCheckpointMapper;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AnalysisRecoveryScannerTest {

    private final AgentCheckpointMapper checkpoints = mock(AgentCheckpointMapper.class);
    private final AnalysisWorkService work = mock(AnalysisWorkService.class);
    private final FailedAnalysisTaskLedger ledger = mock(FailedAnalysisTaskLedger.class);
    private final FailureNotificationService notifications = mock(FailureNotificationService.class);
    private final TaskEventService events = mock(TaskEventService.class);
    private final AnalysisRecoveryScanner scanner =
            new AnalysisRecoveryScanner(checkpoints, work, ledger, notifications, events, 32);

    @Test
    void dueWorkIsConvergedAndItsFailureNotificationIsScheduled() {
        when(work.localNow()).thenReturn(LocalDateTime.now());
        when(checkpoints.findWorkDue(any(LocalDateTime.class), eq(32)))
                .thenReturn(List.of(new AgentCheckpointMapper.WorkDue(7L, "work:v2:GENERAL:digest")));
        when(work.convergeDue(eq(7L), eq("work:v2:GENERAL:digest"), any())).thenAnswer(call -> {
            java.util.function.Consumer<AnalysisWorkService.Work> terminal = call.getArgument(2);
            var current = new AnalysisWorkService.Work();
            current.goal = "goal";
            current.mode = com.example.server.dto.AnalysisMode.GENERAL;
            current.stage = TaskStage.DEAD_LETTERED;
            current.terminalReason = "ANALYSIS_RECOVERY_EXPIRED";
            current.attempts = 3;
            terminal.accept(current);
            return new AnalysisWorkService.TerminalConvergence(current, current.terminalReason);
        });
        when(ledger.recordRecoveryFailure(eq(7L), any(), eq("ANALYSIS_RECOVERY_EXPIRED")))
                .thenReturn(9L);

        scanner.scanDue();

        verify(ledger).recordRecoveryFailure(eq(7L), any(), eq("ANALYSIS_RECOVERY_EXPIRED"));
        verify(notifications).publishById(9L);
        verify(events).signalAnalysis(7L, "goal", com.example.server.dto.AnalysisMode.GENERAL);
        verify(checkpoints, never()).clearDue(anyLong(), anyString());
    }
}
