package com.example.server.service;

import com.example.server.dto.AnalysisMode;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ReuseCandidateServiceTest {
    final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    final ZSetOperations<String, String> zset = mock(ZSetOperations.class);
    @SuppressWarnings("unchecked")
    final SetOperations<String, String> sets = mock(SetOperations.class);

    ReuseCandidateService service() {
        return new ReuseCandidateService(redis);
    }

    void zsetPresent() {
        when(redis.opsForZSet()).thenReturn(zset);
        when(redis.opsForSet()).thenReturn(sets);
    }

    @Test
    void materialAndReportCandidatesAreScopedByUserMatchKeyAndTtl() {
        zsetPresent();
        service().registerMaterial(7L, "a".repeat(64), 11L);
        service().registerReport(7L, "goal", AnalysisMode.REVIEW, 12L);

        verify(zset).add(eq("reuse:materials:7:" + "a".repeat(64)), eq("11"), anyDouble());
        verify(zset).removeRange("reuse:materials:7:" + "a".repeat(64), 0L, -9L);
        verify(redis).expire(eq("reuse:materials:7:" + "a".repeat(64)), eq(Duration.ofDays(7)));
        verify(zset).add(startsWith("reuse:reports:7:"), eq("12"), anyDouble());
        verify(sets).add("reuse:media:11", "reuse:materials:7:" + "a".repeat(64));
    }

    @Test
    void readExcludesTheTargetAndKeepsMostRecentOrder() {
        zsetPresent();
        when(zset.reverseRange("reuse:materials:7:" + "a".repeat(64), 0, -1))
                .thenReturn(new LinkedHashSet<>(List.of("21", "20", "11")));

        assertEquals(List.of(21L, 20L),
                service().materialCandidates(7L, "a".repeat(64), 11L));
    }

    @Test
    void unavailableRedisNeverBreaksNormalProcessing() {
        when(redis.opsForZSet()).thenThrow(new IllegalStateException("redis down"));

        assertTrue(service().materialCandidates(7L, "a".repeat(64), 11L).isEmpty());
        assertDoesNotThrow(() -> service().registerMaterial(7L, "a".repeat(64), 11L));
        assertDoesNotThrow(() -> service().invalidate(11L));
    }

    @Test
    void invalidateRemovesTheMediaFromEveryRegisteredKey() {
        zsetPresent();
        Set<String> keys = new LinkedHashSet<>(List.of("reuse:materials:7:" + "a".repeat(64),
                "reuse:reports:7:hash"));
        when(sets.members("reuse:media:11")).thenReturn(keys);

        service().invalidate(11L);

        verify(zset).remove("reuse:materials:7:" + "a".repeat(64), "11");
        verify(zset).remove("reuse:reports:7:hash", "11");
        verify(redis).delete("reuse:media:11");
    }

    @Test
    void registrationIsSkippedWithoutASourceDigest() {
        assertDoesNotThrow(() -> service().registerMaterial(7L, " ", 11L));
        assertDoesNotThrow(() -> service().registerMaterial(null, "a".repeat(64), 11L));
        verifyNoInteractions(redis);
    }
}
