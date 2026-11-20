package com.example.server.service;

import com.example.server.entity.MediaFile;
import com.example.server.mapper.MediaFileMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.example.server.dto.MediaCleanupResource;
import com.example.server.dto.MediaCleanupManifest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import java.util.NoSuchElementException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MediaLifecycleServiceTest {
    @Test
    void rejectedLateWriteDoesNotExecuteItsCallback() {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        MediaFile row = new MediaFile();
        row.setId(42L);
        row.setDeleted(true);
        when(mapper.lockById(42L)).thenReturn(row);
        MediaLifecycleService lifecycle = new MediaLifecycleService(mapper,
                mock(PlatformTransactionManager.class), new ObjectMapper());
        Runnable write = mock(Runnable.class);
        assertThrows(NoSuchElementException.class, () -> lifecycle.withActiveMedia(42L, () -> {
            write.run();
            return null;
        }));
        verifyNoInteractions(write);
    }

    @Test
    void deletingCollectsResourcesAndInvalidatesCheckpointsBeforeSavingTheTombstone() throws Exception {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        MediaFile row = new MediaFile();
        row.setId(42L);
        row.setUserId(7L);
        when(mapper.lockById(42L)).thenReturn(row);
        when(mapper.saveLifecycle(any(), anyLong())).thenReturn(1);
        ObjectMapper json = new ObjectMapper();
        MediaLifecycleService lifecycle = new MediaLifecycleService(mapper,
                mock(PlatformTransactionManager.class), json);
        List<MediaCleanupResource> refs = new ArrayList<>();
        lifecycle.markDeleted(42L, 7L, refs, () -> refs.add(new MediaCleanupResource("OBJECT", "owned-object")));
        assertTrue(row.getDeleted());
        assertEquals("PENDING", row.getCleanupStatus());
        MediaCleanupManifest manifest = json.readValue(row.getCleanupManifest(), MediaCleanupManifest.class);
        assertEquals("owned-object", manifest.items.getFirst().resource.reference());
        verify(mapper).clearDeletedPayload(42L);
    }

    @Test
    void settlingLateResourceReopensCompletedCleanupWithoutResettingFailedBudget() {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        MediaFile row = new MediaFile();
        row.setId(42L);
        when(mapper.lockById(42L)).thenReturn(row);
        when(mapper.saveLifecycle(any(), anyLong())).thenReturn(1);
        MediaLifecycleService lifecycle = new MediaLifecycleService(mapper,
                mock(PlatformTransactionManager.class), new ObjectMapper());
        String token = lifecycle.reserveResource(42L, new MediaCleanupResource("OBJECT", "frame"), Duration.ofSeconds(120));
        row.setDeleted(true);
        row.setCleanupStatus("DONE");
        lifecycle.settleResource(42L, token);
        assertEquals("PENDING", row.getCleanupStatus());
        assertTrue(lifecycle.manifest(row).items.getFirst().settled);
        assertFalse(lifecycle.manifest(row).items.getFirst().done);
    }

    @Test
    void concurrentReservationsKeepIndependentTokensAndMergeOnlyAfterBothSettle() {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        MediaFile row = new MediaFile();
        row.setId(42L);
        when(mapper.lockById(42L)).thenReturn(row);
        when(mapper.saveLifecycle(any(), anyLong())).thenReturn(1);
        MediaLifecycleService lifecycle = new MediaLifecycleService(mapper,
                mock(PlatformTransactionManager.class), new ObjectMapper());
        MediaCleanupResource vector = new MediaCleanupResource("VECTOR", "42");
        String oldToken = lifecycle.reserveResource(42L, vector, Duration.ofSeconds(120));
        String replacement = lifecycle.reserveResource(42L, vector, Duration.ofSeconds(120));
        assertNotEquals(oldToken, replacement);
        assertEquals(2, lifecycle.manifest(row).items.size());
        lifecycle.settleResource(42L, oldToken);
        assertEquals(2, lifecycle.manifest(row).items.size());
        lifecycle.settleResource(42L, replacement);
        assertEquals(1, lifecycle.manifest(row).items.size());
        assertTrue(lifecycle.manifest(row).items.getFirst().settled);
    }

    @Test
    void runtimeProjectionUsesIndependentCommittedTransactionsEvenInAfterCommitContext() {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        MediaFile row = new MediaFile(); row.setId(42L);
        when(mapper.lockById(42L)).thenReturn(row);
        when(mapper.saveLifecycle(any(), anyLong())).thenReturn(1);
        PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        MediaLifecycleService lifecycle = new MediaLifecycleService(mapper, manager, new ObjectMapper());
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            lifecycle.writeRuntimeProjection(42L, () -> {
                verify(manager, times(1)).commit(any());
                assertFalse(lifecycle.manifest(row).items.getFirst().settled);
                row.setDeleted(true);
                row.setCleanupStatus("DONE");
            });
        } finally {
            TransactionSynchronizationManager.clear();
        }
        var definitions = org.mockito.ArgumentCaptor.forClass(TransactionDefinition.class);
        verify(manager, times(2)).getTransaction(definitions.capture());
        assertTrue(definitions.getAllValues().stream().allMatch(definition ->
                definition.getPropagationBehavior() == TransactionDefinition.PROPAGATION_REQUIRES_NEW));
        verify(manager, times(2)).commit(any());
        assertEquals("PENDING", row.getCleanupStatus());
    }

    @Test
    void runtimeProjectionSkipsDeletedMediaAndSettlesFailureWithoutResettingBudget() {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        MediaFile row = new MediaFile(); row.setId(42L); row.setDeleted(true);
        when(mapper.lockById(42L)).thenReturn(row);
        when(mapper.saveLifecycle(any(), anyLong())).thenReturn(1);
        MediaLifecycleService lifecycle = new MediaLifecycleService(mapper,
                mock(PlatformTransactionManager.class), new ObjectMapper());
        Runnable action = mock(Runnable.class);
        lifecycle.writeRuntimeProjection(42L, action);
        verifyNoInteractions(action);
        row.setDeleted(false);
        assertThrows(IllegalStateException.class, () -> lifecycle.writeRuntimeProjection(42L, () -> {
            row.setDeleted(true);
            row.setCleanupStatus("EXHAUSTED");
            MediaCleanupManifest manifest = lifecycle.manifest(row);
            manifest.items.getFirst().attempts = 5;
            lifecycle.save(row, manifest);
            throw new IllegalStateException("Redis unavailable");
        }));
        assertTrue(lifecycle.manifest(row).items.getFirst().settled);
        assertEquals(5, lifecycle.manifest(row).items.getFirst().attempts);
        assertEquals("EXHAUSTED", row.getCleanupStatus());
    }

    @Test
    void deletedMediaIsUnavailableEvenWhenItsTombstoneStillExists() {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        MediaFile deleted = new MediaFile();
        deleted.setId(42L);
        deleted.setDeleted(true);
        when(mapper.selectById(42L)).thenReturn(deleted);
        MediaLifecycleService lifecycle = new MediaLifecycleService(mapper,
                mock(PlatformTransactionManager.class), new ObjectMapper());

        assertFalse(lifecycle.isActive(42L));
        assertThrows(NoSuchElementException.class, () -> lifecycle.requireActive(42L));
    }

    @Test
    void unknownHistoricalOwnershipIsRetainedAsADiagnosticWithoutSchedulingDeletion() {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        MediaFile row = new MediaFile(); row.setId(42L); row.setUserId(7L);
        when(mapper.lockById(42L)).thenReturn(row);
        when(mapper.saveLifecycle(any(), anyLong())).thenReturn(1);
        MediaLifecycleService lifecycle = new MediaLifecycleService(mapper,
                mock(PlatformTransactionManager.class), new ObjectMapper());
        lifecycle.markDeleted(42L, 7L, List.of(new MediaCleanupResource("RETAINED_UNKNOWN_OWNERSHIP", "legacy-frame")), () -> { });
        MediaCleanupManifest.Item item = lifecycle.manifest(row).items.getFirst();
        assertTrue(item.done);
        assertEquals("UNKNOWN_HISTORICAL_OWNERSHIP_RETAINED", item.error);
        assertEquals("legacy-frame", item.resource.reference());
    }
}
