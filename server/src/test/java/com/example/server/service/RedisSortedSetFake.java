package com.example.server.service;

import org.springframework.data.redis.core.ZSetOperations;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 内存版 ZSET（按 key 独立），用于验证按分数到期与按名次裁剪。 */
final class RedisSortedSetFake {

    private final Map<String, List<Entry>> entries = new HashMap<>();
    final ZSetOperations<String, String> operations = mock(ZSetOperations.class);

    RedisSortedSetFake() {
        when(operations.add(anyString(), anyString(), anyDouble())).thenAnswer(call -> {
            add(call.getArgument(0), call.getArgument(1), call.getArgument(2));
            return true;
        });
        when(operations.rangeByScore(anyString(), anyDouble(), anyDouble())).thenAnswer(call ->
                range(call.getArgument(0), call.getArgument(1), call.getArgument(2)));
        when(operations.removeRangeByScore(anyString(), anyDouble(), anyDouble())).thenAnswer(call -> {
            removeByScore(call.getArgument(0), call.getArgument(1), call.getArgument(2));
            return 1L;
        });
        when(operations.removeRange(anyString(), anyLong(), anyLong())).thenAnswer(call -> {
            removeByRank(call.getArgument(0), call.getArgument(1), call.getArgument(2));
            return 1L;
        });
    }

    List<Entry> entries(String key) {
        return List.copyOf(entries.getOrDefault(key, List.of()));
    }

    private void add(String key, String member, double score) {
        List<Entry> current = entries.computeIfAbsent(key, ignored -> new ArrayList<>());
        current.removeIf(entry -> entry.member().equals(member));
        current.add(new Entry(member, score));
        current.sort(Comparator.comparingDouble(Entry::score));
    }

    private Set<String> range(String key, double min, double max) {
        Set<String> result = new LinkedHashSet<>();
        for (Entry entry : entries.getOrDefault(key, List.of())) {
            if (entry.score() >= min && entry.score() <= max) result.add(entry.member());
        }
        return result;
    }

    private void removeByScore(String key, double min, double max) {
        List<Entry> current = entries.getOrDefault(key, List.of());
        current.removeIf(entry -> entry.score() >= min && entry.score() <= max);
    }

    private void removeByRank(String key, long start, long end) {
        List<Entry> current = entries.getOrDefault(key, List.of());
        int size = current.size();
        if (size == 0) return;
        int from = (int) (start < 0 ? Math.max(0, size + start) : Math.min(start, size));
        int to = (int) (end < 0 ? size + end : Math.min(end, size - 1));
        if (to < from) return;
        current.subList(from, to + 1).clear();
    }

    record Entry(String member, double score) { }
}
