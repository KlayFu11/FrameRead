package com.example.server.service;

import com.example.server.dto.AnalysisMode;
import com.example.server.utils.AnalysisTaskKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 跨媒体复用候选的 Redis 提示。
 *
 * <p>Redis 只保存“可能可复用”的媒体引用，权威事实仍由材料、工作记录和媒体生命周期在
 * MySQL 中核验。提示缺失、过期或 Redis 不可用时调用方直接走正常处理，不扫描全库补齐。</p>
 */
@Service
public class ReuseCandidateService {
    private static final Logger log = LoggerFactory.getLogger(ReuseCandidateService.class);
    static final Duration TTL = Duration.ofDays(7);
    static final int MAX_CANDIDATES = 8;
    private static final String MATERIAL_PREFIX = "reuse:materials:";
    private static final String REPORT_PREFIX = "reuse:reports:";
    private static final String MEDIA_INDEX_PREFIX = "reuse:media:";

    private final StringRedisTemplate redis;

    public ReuseCandidateService(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public void registerMaterial(Long userId, String sourceSha256, Long mediaId) {
        if (userId == null || mediaId == null || sourceSha256 == null || sourceSha256.isBlank()) return;
        register(MATERIAL_PREFIX + userId + ":" + sourceSha256, mediaId);
    }

    public void registerReport(Long userId, String goal, AnalysisMode mode, Long mediaId) {
        if (userId == null || mediaId == null || goal == null || goal.isBlank() || mode == null) return;
        register(REPORT_PREFIX + userId + ":" + AnalysisTaskKeys.goalDigest(goal, mode), mediaId);
    }

    /** 返回最近的候选媒体；每条仍须由调用方回读 MySQL 核验属主、有效性和权威提交。 */
    public List<Long> materialCandidates(Long userId, String sourceSha256, Long excludeMediaId) {
        if (userId == null || sourceSha256 == null || sourceSha256.isBlank()) return List.of();
        return read(MATERIAL_PREFIX + userId + ":" + sourceSha256, excludeMediaId);
    }

    public List<Long> reportCandidates(Long userId, String goal, AnalysisMode mode, Long excludeMediaId) {
        if (userId == null || goal == null || goal.isBlank() || mode == null) return List.of();
        return read(REPORT_PREFIX + userId + ":" + AnalysisTaskKeys.goalDigest(goal, mode), excludeMediaId);
    }

    /** 删除提交后移除该媒体的全部提示；失败只保留诊断，不改变删除事实。 */
    public void invalidate(Long mediaId) {
        if (mediaId == null) return;
        String index = MEDIA_INDEX_PREFIX + mediaId;
        try {
            Set<String> keys = redis.opsForSet().members(index);
            if (keys != null) {
                for (String key : keys) {
                    if (key == null || key.isBlank()) continue;
                    redis.opsForZSet().remove(key, mediaId.toString());
                }
            }
            redis.delete(index);
        } catch (RuntimeException unavailable) {
            log.warn("reuse_candidate_invalidate_failed mediaId={}", mediaId, unavailable);
        }
    }

    private void register(String key, Long mediaId) {
        String member = mediaId.toString();
        long score = System.currentTimeMillis();
        try {
            redis.opsForZSet().add(key, member, score);
            // 先设置有效期，即使后续裁剪失败也不会留下永久候选。
            redis.expire(key, TTL);
            // 每个匹配键只保留最近的少量候选，避免长期占用内存。
            redis.opsForZSet().removeRange(key, 0L, -(MAX_CANDIDATES + 1L));
            String index = MEDIA_INDEX_PREFIX + mediaId;
            redis.opsForSet().add(index, key);
            redis.expire(index, TTL);
        } catch (RuntimeException unavailable) {
            log.warn("reuse_candidate_register_failed key={}", key, unavailable);
        }
    }

    private List<Long> read(String key, Long excludeMediaId) {
        Set<String> members;
        try {
            members = redis.opsForZSet().reverseRange(key, 0, -1);
        } catch (RuntimeException unavailable) {
            log.warn("reuse_candidate_read_failed key={}", key, unavailable);
            return List.of();
        }
        if (members == null || members.isEmpty()) return List.of();
        List<Long> result = new ArrayList<>();
        for (String member : members) {
            if (member == null || member.isBlank()) continue;
            try {
                Long mediaId = Long.valueOf(member);
                if (!mediaId.equals(excludeMediaId) && !result.contains(mediaId)) result.add(mediaId);
            } catch (NumberFormatException invalid) {
                log.warn("reuse_candidate_member_invalid key={}", key);
            }
        }
        return List.copyOf(result);
    }
}
