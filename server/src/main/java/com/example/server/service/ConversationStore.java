package com.example.server.service;

import com.example.server.dto.ConversationTurn;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 追问对话的临时存储，归属到 {@code (mediaId, 作用域, 报告完成身份)}。
 *
 * <p>每条记录以服务器写入时间计期，读写都先剔除过期记录再应用每组 10 轮上限。
 * 旧版明文列表不属于新对话，只按原键 TTL 自然到期。
 */
@Service
public class ConversationStore {

    private static final Logger log = LoggerFactory.getLogger(ConversationStore.class);
    static final int MAX_TURNS = 10;
    static final Duration RETENTION = Duration.ofDays(7);
    private static final String KEY_PREFIX = "followup:history:v2:";

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public ConversationStore(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this(redisTemplate, objectMapper, Clock.systemUTC());
    }

    ConversationStore(StringRedisTemplate redisTemplate, ObjectMapper objectMapper, Clock clock) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    public List<ConversationTurn> load(Long mediaId, String scope, String completionId) {
        String key = key(mediaId, scope, completionId);
        Set<String> values;
        try {
            values = redisTemplate.opsForZSet().rangeByScore(key, expiryBoundary(), Double.MAX_VALUE);
        } catch (RuntimeException error) {
            throw new ConversationUnavailableException("FOLLOW_UP_HISTORY_READ_FAILED", error);
        }
        if (values == null || values.isEmpty()) return List.of();
        List<ConversationTurn> turns = new ArrayList<>();
        for (String value : values) {
            ConversationTurn turn = parse(value, mediaId);
            if (turn == null || turn.at() < expiryBoundary() || !completionId.equals(turn.completionId())) continue;
            turns.add(turn);
        }
        return turns.size() <= MAX_TURNS ? turns : turns.subList(turns.size() - MAX_TURNS, turns.size());
    }

    /** 追加一轮问答；写入未获确认时抛出，由调用方按未保存处理。 */
    public void append(Long mediaId, String scope, String completionId, String question, String answer) {
        String key = key(mediaId, scope, completionId);
        ConversationTurn turn = new ConversationTurn(question, answer, completionId, clock.millis());
        ZSetOperations<String, String> zset = redisTemplate.opsForZSet();
        try {
            zset.add(key, objectMapper.writeValueAsString(turn), turn.at());
            zset.removeRangeByScore(key, 0, Math.nextDown(expiryBoundary()));
            zset.removeRange(key, 0, -(MAX_TURNS + 1));
            redisTemplate.expire(key, RETENTION);
        } catch (Exception error) {
            throw new ConversationUnavailableException("FOLLOW_UP_HISTORY_WRITE_FAILED", error);
        }
    }

    private ConversationTurn parse(String value, Long mediaId) {
        try {
            return objectMapper.readValue(value, ConversationTurn.class);
        } catch (Exception error) {
            log.warn("follow_up_history_record_invalid mediaId={}", mediaId, error);
            return null;
        }
    }

    private double expiryBoundary() {
        return clock.millis() - RETENTION.toMillis();
    }

    private String key(Long mediaId, String scope, String completionId) {
        return KEY_PREFIX + mediaId + ":" + scope + ":" + completionId;
    }
}
