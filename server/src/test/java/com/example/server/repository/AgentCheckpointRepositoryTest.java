package com.example.server.repository;

import com.example.server.dto.AgentState;
import com.example.server.dto.TaskStage;
import com.example.server.mapper.AgentCheckpointMapper;
import com.example.server.service.MediaLifecycleService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentCheckpointRepositoryTest {
    @Test
    void reloadingAnOldPlanCannotRewindTheCurrentStage() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashes = mock(HashOperations.class);
        when(redis.opsForHash()).thenReturn(hashes);
        Map<Object, Object> cache = new HashMap<>();
        when(hashes.get(eq("key"), any())).thenAnswer(call -> cache.get(call.getArgument(1)));
        doAnswer(call -> { cache.put(call.getArgument(1), call.getArgument(2)); return null; })
                .when(hashes).put(eq("key"), any(), any());
        AgentCheckpointMapper mapper = mock(AgentCheckpointMapper.class);
        when(mapper.findPayload(7L, "goal:plan")).thenReturn("{\"understoodGoal\":\"goal\",\"tasks\":[\"task\"]}");
        when(mapper.findStage(7L, "goal:plan")).thenReturn("PLAN_COMPLETED");
        when(mapper.findStage(7L, "goal:stage")).thenReturn("CRITIC_STARTED");
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        when(lifecycle.isActive(7L)).thenReturn(true);
        doAnswer(call -> { ((Runnable) call.getArgument(1)).run(); return null; })
                .when(lifecycle).writeRuntimeProjection(anyLong(), any());
        AgentCheckpointRepository repository = new AgentCheckpointRepository(redis, new ObjectMapper(), mapper, lifecycle);

        assertNotNull(repository.read(7L, "goal:plan", "key", "plan", AgentState.AgentPlan.class));
        assertEquals(TaskStage.CRITIC_STARTED, repository.readStage(7L, "goal:stage", "key"));
        assertEquals("CRITIC_STARTED", cache.get("stage"));
    }

    @Test
    void deletedMediaCannotReadCachedCheckpointOrStage() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        AgentCheckpointMapper mapper = mock(AgentCheckpointMapper.class);
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        AgentCheckpointRepository repository = new AgentCheckpointRepository(redis, new ObjectMapper(), mapper, lifecycle);

        assertNull(repository.read(7L, "goal:result", "key", "result", String.class));
        assertNull(repository.readStage(7L, "goal:stage", "key"));
        verifyNoInteractions(redis, mapper);
    }

    @Test
    void deletedMediaCannotWriteAnyCheckpointKind() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        AgentCheckpointMapper mapper = mock(AgentCheckpointMapper.class);
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        doThrow(new java.util.NoSuchElementException("deleted")).when(lifecycle).lockActive(7L);
        AgentCheckpointRepository repository = new AgentCheckpointRepository(redis, new ObjectMapper(), mapper, lifecycle);

        assertThrows(java.util.NoSuchElementException.class,
                () -> repository.write(7L, "result", "stage", "key", "result", TaskStage.COMPLETED, "late"));
        assertThrows(java.util.NoSuchElementException.class,
                () -> repository.writeStandalone(7L, "context", "key", "context", TaskStage.COMPLETED, "late"));
        assertThrows(java.util.NoSuchElementException.class,
                () -> repository.writeStage(7L, "stage", "key", TaskStage.COMPLETED));
        verifyNoInteractions(redis, mapper);
    }

    @Test
    void revisionTransactionLocksMediaBeforeReadingOrDeletingScopeAndNeverReadsRedis() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        AgentCheckpointMapper mapper = mock(AgentCheckpointMapper.class);
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        when(mapper.findPayload(7L, "revision")).thenReturn("\"pending\"");
        AgentCheckpointRepository repository = new AgentCheckpointRepository(redis, new ObjectMapper(), mapper, lifecycle);

        assertEquals("pending", repository.readLocked(7L, "revision", String.class));
        repository.deleteByPrefix(7L, "goal:");

        var ordered = inOrder(lifecycle, mapper);
        ordered.verify(lifecycle).lockActive(7L);
        ordered.verify(mapper).findPayload(7L, "revision");
        ordered.verify(lifecycle).lockActive(7L);
        ordered.verify(mapper).deleteByPrefix(7L, "goal:");
        verifyNoInteractions(redis);
    }

    @Test
    void stageCachePublicationUsesTheLifecycleLeaseAndSkipsRedisWhenRejected() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        AgentCheckpointMapper mapper = mock(AgentCheckpointMapper.class);
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        AgentCheckpointRepository repository = new AgentCheckpointRepository(redis, new ObjectMapper(), mapper, lifecycle);

        repository.writeStage(7L, "stage", "key", TaskStage.COMPLETED);

        verify(mapper).upsert(7L, "stage", "COMPLETED", null);
        verify(lifecycle).writeRuntimeProjection(eq(7L), any());
        verifyNoInteractions(redis);
    }

    @Test
    void rehydrationDefersItsIndependentRuntimeLeaseUntilTheOuterCommit() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashes = mock(HashOperations.class);
        when(redis.opsForHash()).thenReturn(hashes);
        AgentCheckpointMapper mapper = mock(AgentCheckpointMapper.class);
        when(mapper.findPayload(7L, "result")).thenReturn("\"saved\"");
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        when(lifecycle.isActive(7L)).thenReturn(true);
        doAnswer(call -> { ((Runnable) call.getArgument(1)).run(); return null; })
                .when(lifecycle).writeRuntimeProjection(anyLong(), any());
        AgentCheckpointRepository repository = new AgentCheckpointRepository(redis, new ObjectMapper(), mapper, lifecycle);
        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertEquals("saved", repository.read(7L, "result", "key", "result", String.class));
            verify(lifecycle, never()).writeRuntimeProjection(anyLong(), any());
            verify(hashes, never()).put(any(), any(), any());
            org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations()
                    .forEach(sync -> sync.afterCommit());
            verify(lifecycle).writeRuntimeProjection(eq(7L), any());
            verify(hashes).put("key", "result", "\"saved\"");
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
            org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }
}
