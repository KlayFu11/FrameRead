package com.example.server.service;

import com.example.server.dto.MediaCleanupManifest;
import com.example.server.dto.MediaCleanupResource;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.MediaFileMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MediaCleanupServiceTest {
    private final MediaFileMapper mapper = mock(MediaFileMapper.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final MediaLifecycleService lifecycle = new MediaLifecycleService(mapper, transactions, new ObjectMapper());
    private final MediaCleanupHandler handler = mock(MediaCleanupHandler.class);
    private final MediaFile row = new MediaFile();

    private MediaCleanupService cleanup(int maxAttempts) {
        row.setId(42L);
        row.setDeleted(true);
        row.setCleanupStatus("PENDING");
        when(mapper.lockById(42L)).thenReturn(row);
        when(mapper.selectTombstone(42L)).thenReturn(row);
        when(mapper.saveLifecycle(any(), anyLong())).thenReturn(1);
        when(handler.kind()).thenReturn("OBJECT");
        return new MediaCleanupService(mapper, lifecycle, transactions, List.of(handler), maxAttempts, 1);
    }

    private MediaCleanupManifest.Item addResource(boolean settled, long leaseUntil) {
        MediaCleanupManifest manifest = new MediaCleanupManifest();
        MediaCleanupManifest.Item item = new MediaCleanupManifest.Item();
        item.token = "upload-token";
        item.resource = new MediaCleanupResource("OBJECT", "only-this-media-object");
        item.settled = settled;
        item.leaseUntil = leaseUntil;
        manifest.items.add(item);
        lifecycle.save(row, manifest);
        return item;
    }

    @Test
    void liveUploadReservationDelaysCleanupWithoutSpendingAnAttempt() {
        MediaCleanupService cleanup = cleanup(5);
        addResource(false, System.currentTimeMillis() + 120_000);
        cleanup.cleanupNow(42L);
        verify(handler, never()).clean(any(), any());
        assertEquals(0, lifecycle.manifest(row).items.getFirst().attempts);
        assertEquals("PENDING", row.getCleanupStatus());
    }

    @Test
    void exhaustedCleanupSurvivesRestartAndRequiresExplicitBudgetReset() {
        MediaCleanupService cleanup = cleanup(1);
        addResource(true, 0);
        doThrow(new IllegalStateException("secret URL must not persist")).when(handler).clean(any(), any());
        cleanup.cleanupNow(42L);
        assertEquals("EXHAUSTED", row.getCleanupStatus());
        assertFalse(row.getCleanupManifest().contains("secret"));
        new MediaCleanupService(mapper, lifecycle, transactions, List.of(handler), 1, 1).cleanupNow(42L);
        verify(handler, times(1)).clean(42L, "only-this-media-object");
        cleanup.retryExhausted(42L);
        doNothing().when(handler).clean(any(), any());
        cleanup.cleanupNow(42L);
        assertEquals("DONE", row.getCleanupStatus());
        assertTrue(row.getDeleted());
        verify(handler, times(2)).clean(42L, "only-this-media-object");
    }

    @Test
    void resourceSettlingDuringCleanupInvalidatesTheOldCleanupCompletion() {
        MediaCleanupService cleanup = cleanup(5);
        addResource(false, 0);
        doAnswer(call -> {
            lifecycle.settleResource(42L, "upload-token");
            return null;
        }).when(handler).clean(any(), any());
        cleanup.cleanupNow(42L);
        assertEquals("PENDING", row.getCleanupStatus());
        assertFalse(lifecycle.manifest(row).items.getFirst().done);
        doNothing().when(handler).clean(any(), any());
        cleanup.cleanupNow(42L);
        assertEquals("DONE", row.getCleanupStatus());
    }

    @Test
    void liveAbandonedCandidateIsDurableAndUnknownWriteCannotBeCompletedByExpiry() {
        MediaCleanupService cleanup = cleanup(1);
        row.setDeleted(false);
        String token = lifecycle.reserveCandidate(42L, "attempt", new MediaCleanupResource("OBJECT", "candidate"),
                java.time.Duration.ofSeconds(120));
        lifecycle.settleCandidate(42L, token, false);
        lifecycle.abandonCandidates(42L, "attempt");
        cleanup.cleanupNow(42L);
        verify(handler, never()).clean(any(), any());
        assertEquals("UNSETTLED", row.getCleanupStatus());
        assertFalse(lifecycle.manifest(row).items.getFirst().done);
        lifecycle.settleCandidate(42L, token, true);
        cleanup.cleanupNow(42L);
        verify(handler).clean(42L, "candidate");
        assertEquals("DONE", row.getCleanupStatus());
    }

    @Test
    void liveCandidateFailureBudgetSurvivesWorkerRestartAndMaintenanceReset() {
        var cleanup = cleanup(1); row.setDeleted(false);
        String token = lifecycle.reserveCandidate(42L, "attempt", new MediaCleanupResource("OBJECT", "candidate"),
                java.time.Duration.ofSeconds(120));
        lifecycle.settleCandidate(42L, token, true); lifecycle.abandonCandidates(42L, "attempt");
        doThrow(new IllegalStateException("storage unavailable")).when(handler).clean(42L, "candidate");
        cleanup.cleanupNow(42L);
        assertEquals("EXHAUSTED", row.getCleanupStatus());
        var restarted = new MediaCleanupService(mapper, lifecycle, transactions, List.of(handler), 1, 1);
        restarted.cleanupNow(42L);
        verify(handler, times(1)).clean(42L, "candidate");
        restarted.retryExhausted(42L);
        doNothing().when(handler).clean(42L, "candidate");
        restarted.cleanupNow(42L);
        assertEquals("DONE", row.getCleanupStatus());
        assertFalse(row.getDeleted());
    }

    @Test
    void expiredUnadoptedCandidateIsCollectedButAdoptedCandidateIsRetained() {
        var cleanup = cleanup(5); row.setDeleted(false);
        String token = lifecycle.reserveCandidate(42L, "old", new MediaCleanupResource("OBJECT", "candidate"),
                java.time.Duration.ofSeconds(120));
        lifecycle.settleCandidate(42L, token, true);
        var manifest = lifecycle.manifest(row);
        manifest.items.getFirst().attemptLeaseUntil = 0;
        lifecycle.save(row, manifest);
        cleanup.cleanupNow(42L);
        verify(handler).clean(42L, "candidate");
        assertEquals("DONE", row.getCleanupStatus());
        String adopted = lifecycle.reserveCandidate(42L, "new", new MediaCleanupResource("OBJECT", "adopted"),
                java.time.Duration.ofSeconds(120));
        lifecycle.settleCandidate(42L, adopted, true);
        lifecycle.adoptCandidates(row, "new", java.util.Set.of("adopted"));
        cleanup.cleanupNow(42L);
        verify(handler, never()).clean(42L, "adopted");
        row.setDeleted(true); row.setCleanupStatus("PENDING");
        cleanup.cleanupNow(42L);
        verify(handler).clean(42L, "adopted");
    }
}
