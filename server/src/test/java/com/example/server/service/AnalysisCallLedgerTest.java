package com.example.server.service;

import com.example.server.entity.AnalysisModelCall;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.AnalysisModelCallMapper;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.NoSuchElementException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AnalysisCallLedgerTest {

    private final AnalysisModelCallMapper mapper = mock(AnalysisModelCallMapper.class);
    private final MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
    private final AnalysisCallLedger ledger = new AnalysisCallLedger(mapper, lifecycle);

    @Test
    void callIdentityIsRegisteredBeforeAnySettlement() {
        Clock clock = Clock.fixed(Instant.EPOCH, ZoneOffset.ofHours(9));
        new AnalysisCallLedger(mapper, lifecycle, clock).register(7L, "admission", "operation", "model", "call-1");

        org.mockito.ArgumentCaptor<AnalysisModelCall> captor =
                org.mockito.ArgumentCaptor.forClass(AnalysisModelCall.class);
        verify(mapper).insert(captor.capture());
        assertEquals("call-1", captor.getValue().getCallId());
        assertEquals(AnalysisCallLedger.REGISTERED, captor.getValue().getState());
        assertEquals(LocalDateTime.of(1970, 1, 1, 9, 0), captor.getValue().getCreatedAt());
        assertEquals(captor.getValue().getCreatedAt(), captor.getValue().getUpdatedAt());
    }

    @Test
    void lateReceiptSettlesOnceByTheOriginalCallIdentityAndKeepsItsDiagnostic() {
        MediaFile media = new MediaFile();
        media.setId(7L);
        when(lifecycle.requireActive(7L)).thenReturn(media);
        AnalysisModelCall call = new AnalysisModelCall();
        call.setCallId("call-1");
        call.setMediaId(7L);
        call.setState(AnalysisCallLedger.UNKNOWN);
        call.setDiagnostic("CALL_LOST");
        when(mapper.findByCallId("call-1")).thenReturn(call);
        when(mapper.settleIfOpen(eq("call-1"), eq(AnalysisCallLedger.SETTLED_LATE), eq(9L),
                eq(0.5D), eq("LATE_RECEIPT"), any(LocalDateTime.class))).thenReturn(1, 0);

        assertTrue(ledger.settleLate("call-1", 9, 0.5));
        assertFalse(ledger.settleLate("call-1", 9, 0.5));
        verify(lifecycle, times(2)).requireActive(7L);
    }

    @Test
    void terminalAdmissionMarksOnlyCallsBoundToItsAdmission() {
        when(mapper.markLostByAdmission(7L, "admission", "CALL_LOST")).thenReturn(2);

        assertEquals(2, ledger.markLostForAdmission(7L, "admission"));

        verify(mapper).markLostByAdmission(7L, "admission", "CALL_LOST");
        verify(mapper, never()).markLost(anyLong(), anyString(), anyString());
    }

    @Test
    void lateReceiptForDeletedMediaOrUnknownCallIsNotWritten() {
        when(mapper.findByCallId("missing")).thenReturn(null);
        assertFalse(ledger.settleLate("missing", 1, 0.1));

        AnalysisModelCall call = new AnalysisModelCall();
        call.setCallId("call-2");
        call.setMediaId(7L);
        when(mapper.findByCallId("call-2")).thenReturn(call);
        when(lifecycle.requireActive(7L)).thenThrow(new NoSuchElementException("deleted"));

        assertThrows(NoSuchElementException.class, () -> ledger.settleLate("call-2", 1, 0.1));
        verify(mapper, never()).settleIfOpen(eq("call-2"), anyString(), anyLong(), anyDouble(), anyString(), any());
    }

    @Test
    void budgetListenerUsageFailureStillSettlesThePendingCallLedger() {
        java.util.concurrent.atomic.AtomicReference<String> settledCall = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicLong settledTokens = new java.util.concurrent.atomic.AtomicLong();
        AgentExecutionBudget.BudgetListener listener = new AgentExecutionBudget.BudgetListener() {
            @Override
            public String onCallRegistered(String category) {
                return "call-budget-1";
            }

            @Override
            public void onUsage(String category, long tokens, double cost, boolean known) {
                throw new AgentExecutionBudget.BudgetExceededException("exceeded");
            }

            @Override
            public void onCallSettled(String callId, String outcome, long tokens, double cost, String diagnostic) {
                settledCall.set(callId);
                settledTokens.set(tokens);
            }
        };

        try (var ignored = AgentExecutionBudget.open(10_000L, 10L, 100L, 0D, listener)) {
            AgentExecutionBudget.recordCall("model");
            assertThrows(AgentExecutionBudget.BudgetExceededException.class,
                    () -> AgentExecutionBudget.recordUsage("model", 150L, 0D, true));
        }

        assertEquals("call-budget-1", settledCall.get());
        assertEquals(150L, settledTokens.get());
    }

    @Test
    void callLimitUsageFailureStillSettlesPendingCallAsNotSent() {
        java.util.concurrent.atomic.AtomicReference<String> settledCall = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<String> settledOutcome = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<String> settledDiagnostic = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicInteger registerCount = new java.util.concurrent.atomic.AtomicInteger();
        AgentExecutionBudget.BudgetListener listener = new AgentExecutionBudget.BudgetListener() {
            @Override
            public String onCallRegistered(String category) {
                return "call-limit-" + registerCount.incrementAndGet();
            }

            @Override
            public void onUsage(String category, long tokens, double cost, boolean known) {
                if (registerCount.get() > 1) {
                    throw new IllegalStateException("usage callback boom");
                }
            }

            @Override
            public void onCallSettled(String callId, String outcome, long tokens, double cost, String diagnostic) {
                settledCall.set(callId);
                settledOutcome.set(outcome);
                settledDiagnostic.set(diagnostic);
            }
        };

        try (var ignored = AgentExecutionBudget.open(10_000L, 1L, 100L, 0D, listener)) {
            AgentExecutionBudget.recordCall("model");
            AgentExecutionBudget.recordUsage("model", 10L, 0D, true);
            IllegalStateException error = assertThrows(IllegalStateException.class,
                    () -> AgentExecutionBudget.recordCall("model"));
            assertEquals("usage callback boom", error.getMessage());
            assertFalse(error instanceof AgentExecutionBudget.DeadlineExceededException);
        }

        assertEquals("call-limit-2", settledCall.get());
        assertEquals("NOT_SENT", settledOutcome.get());
        assertEquals("CALL_LIMIT", settledDiagnostic.get());
    }
}
