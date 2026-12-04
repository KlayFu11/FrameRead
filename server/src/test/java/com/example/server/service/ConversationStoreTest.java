package com.example.server.service;

import com.example.server.dto.ConversationTurn;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class ConversationStoreTest {

    private final MutableTestClock clock = new MutableTestClock(Instant.parse("2026-11-24T00:00:00Z"));
    private final RedisSortedSetFake backing = new RedisSortedSetFake();
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final ConversationStore store = new ConversationStore(redis, new ObjectMapper(), clock);

    ConversationStoreTest() {
        when(redis.opsForZSet()).thenReturn(backing.operations);
    }

    @Test
    void groupsTurnsByReportCompletionAndKeepsOnlyTheLatestTen() {
        for (int index = 0; index < 12; index++) {
            clock.advance(Duration.ofMinutes(1));
            store.append(7L, "scope", "report-1", "q" + index, "a" + index);
        }
        store.append(7L, "scope", "report-2", "other", "answer");

        List<ConversationTurn> turns = store.load(7L, "scope", "report-1");
        assertEquals(10, turns.size());
        assertEquals("q2", turns.get(0).question());
        assertEquals("q11", turns.get(9).question());
        assertEquals("report-1", turns.get(9).completionId());
        assertEquals(List.of("other"), store.load(7L, "scope", "report-2").stream()
                .map(ConversationTurn::question).toList());
        assertTrue(store.load(7L, "scope", "report-3").isEmpty());
    }

    @Test
    void expiredTurnsAreDroppedByTheirOwnWriteTime() {
        store.append(7L, "scope", "report-1", "old", "answer");
        clock.advance(Duration.ofDays(6));
        store.append(7L, "scope", "report-1", "recent", "answer");

        assertEquals(2, store.load(7L, "scope", "report-1").size());

        clock.advance(Duration.ofDays(2));
        List<ConversationTurn> remaining = store.load(7L, "scope", "report-1");
        assertEquals(1, remaining.size());
        assertEquals("recent", remaining.get(0).question());

        clock.advance(Duration.ofDays(7));
        assertTrue(store.load(7L, "scope", "report-1").isEmpty());
    }

    @Test
    void readFailureIsNotSilentlyTreatedAsEmptyHistory() {
        when(backing.operations.rangeByScore(anyString(), anyDouble(), anyDouble()))
                .thenThrow(new IllegalStateException("redis unavailable"));

        ConversationUnavailableException error = assertThrows(ConversationUnavailableException.class,
                () -> store.load(7L, "scope", "report-1"));
        assertEquals("FOLLOW_UP_HISTORY_READ_FAILED", error.getMessage());
    }

    @Test
    void writeFailureIsReportedToTheCaller() {
        when(backing.operations.add(anyString(), anyString(), anyDouble()))
                .thenThrow(new IllegalStateException("redis unavailable"));

        ConversationUnavailableException error = assertThrows(ConversationUnavailableException.class,
                () -> store.append(7L, "scope", "report-1", "q", "a"));
        assertEquals("FOLLOW_UP_HISTORY_WRITE_FAILED", error.getMessage());
    }
}
