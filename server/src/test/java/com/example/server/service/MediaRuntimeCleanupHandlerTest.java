package com.example.server.service;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MediaRuntimeCleanupHandlerTest {
    @Test
    void removesMediaScopedRuntimeKeysAndUsesAtomicOwnerComparisonForSharedHints() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        List<String> scannedPatterns = new ArrayList<>();
        when(redis.scan(any(ScanOptions.class))).thenAnswer(call -> {
            ScanOptions options = call.getArgument(0);
            String pattern = options.getPattern();
            scannedPatterns.add(pattern);
            String key = pattern.equals("analysis:context-owner:*") ? "analysis:context-owner:hash"
                    : pattern.equals("analysis:completed:*") ? "analysis:completed:hash:goal" : null;
            Cursor<String> cursor = mock(Cursor.class);
            if (key != null) {
                when(cursor.hasNext()).thenReturn(true, false);
                when(cursor.next()).thenReturn(key);
            }
            return cursor;
        });
        MediaRuntimeCleanupHandler cleanup = new MediaRuntimeCleanupHandler(redis, mock(AgentTelemetry.class));

        cleanup.clean(42L, "42");

        assertTrue(scannedPatterns.containsAll(List.of("analysis:active:media-42:*",
                "analysis:attempts:media-42:*", "followup:history:42:*", "followup:history:v2:42:*")));
        verify(redis).delete(argThat((java.util.Collection<String> keys) ->
                keys.containsAll(List.of("agent:feedback:42", "agent:feedback:v2:42"))));
        verify(redis).execute(any(RedisScript.class), eq(List.of("analysis:context-owner:hash")), eq("42"));
        verify(redis).execute(any(RedisScript.class), eq(List.of("analysis:completed:hash:goal")), eq("42"));
        verify(redis, never()).delete("analysis:context-owner:hash");
        verify(redis, never()).delete("analysis:completed:hash:goal");
    }
}
