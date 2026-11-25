package com.example.server.service;

import com.example.server.entity.AnalysisModelCall;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.AnalysisModelCallMapper;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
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
        ledger.register(7L, "admission", "operation", "model", "call-1");

        org.mockito.ArgumentCaptor<AnalysisModelCall> captor =
                org.mockito.ArgumentCaptor.forClass(AnalysisModelCall.class);
        verify(mapper).insert(captor.capture());
        assertEquals("call-1", captor.getValue().getCallId());
        assertEquals(AnalysisCallLedger.REGISTERED, captor.getValue().getState());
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
}
