package com.example.server.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.SetOperations;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentTelemetryLifecycleTest {
    @Test
    void positiveMediaTraceWritesUseTheDurableRuntimeProjectionGuard() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.opsForValue()).thenReturn(mock(ValueOperations.class));
        when(redis.opsForSet()).thenReturn(mock(SetOperations.class));
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        when(lifecycle.isActive(42L)).thenReturn(true);
        doAnswer(call -> { ((Runnable) call.getArgument(1)).run(); return null; })
                .when(lifecycle).writeRuntimeProjection(eq(42L), any(Runnable.class));
        AgentTelemetry telemetry = new AgentTelemetry(redis, new ObjectMapper().findAndRegisterModules(), lifecycle);

        String trace = telemetry.start(42L, "goal");
        telemetry.flush(trace);

        verify(lifecycle, times(2)).writeRuntimeProjection(eq(42L), any(Runnable.class));
    }

    @Test
    void deletedMediaCannotReadInMemoryTracesOrFlushThemBackIntoRedis() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.opsForValue()).thenReturn(mock(ValueOperations.class));
        when(redis.opsForSet()).thenReturn(mock(SetOperations.class));
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        when(lifecycle.isActive(42L)).thenReturn(true);
        AgentTelemetry telemetry = new AgentTelemetry(redis, new ObjectMapper().findAndRegisterModules(), lifecycle);
        String trace = telemetry.start(42L, "goal");
        assertFalse(telemetry.latest(42L, "goal").isEmpty());
        when(lifecycle.isActive(42L)).thenReturn(false);
        clearInvocations(redis);

        assertTrue(telemetry.latest(42L, "goal").isEmpty());
        telemetry.flush(trace);

        verifyNoInteractions(redis);
    }

    @Test
    void offlineNegativeTaskIdsRemainUsableWithoutMediaRows() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.opsForValue()).thenReturn(mock(ValueOperations.class));
        when(redis.opsForSet()).thenReturn(mock(SetOperations.class));
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        AgentTelemetry telemetry = new AgentTelemetry(redis, new ObjectMapper().findAndRegisterModules(), lifecycle);
        String trace = telemetry.start(-1L, "offline goal");
        telemetry.flush(trace);
        assertFalse(telemetry.latest(-1L, "offline goal").isEmpty());
        verifyNoInteractions(lifecycle);
    }

    @Test
    void adapterUsagePreservesUnknownCostAndEstimatedTokens() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.opsForValue()).thenReturn(mock(ValueOperations.class));
        when(redis.opsForSet()).thenReturn(mock(SetOperations.class));
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        AgentTelemetry telemetry = new AgentTelemetry(redis, new ObjectMapper().findAndRegisterModules(), lifecycle);

        telemetry.start(-1L, "embedding usage");
        telemetry.recordUsage("embedding", 7, 0, false);

        Map<String, Object> snapshot = telemetry.latest(-1L, "embedding usage");
        Map<?, ?> counters = (Map<?, ?>) snapshot.get("counters");
        assertEquals(7L, counters.get("embeddingTokensEstimated"));
        assertEquals(1L, counters.get("unknownUsages"));
        assertEquals(7L, telemetry.currentUsage().estimatedTokens());
    }
}
