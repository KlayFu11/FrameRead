package com.example.server.service;

import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

@Component
public class MediaRuntimeCleanupHandler implements MediaCleanupHandler {
    private static final DefaultRedisScript<Long> DELETE_IF_OWNER = new DefaultRedisScript<>(
            "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) else return 0 end", Long.class);
    private final StringRedisTemplate redis;
    private final AgentTelemetry telemetry;

    public MediaRuntimeCleanupHandler(StringRedisTemplate redis, AgentTelemetry telemetry) {
        this.redis = redis;
        this.telemetry = telemetry;
    }

    @Override
    public String kind() { return "RUNTIME_REDIS"; }

    @Override
    public void clean(Long mediaId, String reference) {
        redis.delete(List.of("media:md5:" + mediaId, "transcription:active:" + mediaId,
                "transcription:state:" + mediaId, "agent:feedback:" + mediaId,
                "agent:feedback:v2:" + mediaId));
        // SCAN 支持目标索引丢失后的确定性回收，不依赖即将删除的 checkpoint 数据。
        for (String pattern : List.of("agent:checkpoint:" + mediaId, "agent:checkpoint:" + mediaId + ":*",
                "agent:trace:task:" + mediaId + ":*", "analysis:active:media-" + mediaId + ":*",
                "analysis:attempts:media-" + mediaId + ":*", "followup:history:" + mediaId + ":*",
                "followup:history:v2:" + mediaId + ":*")) {
            try (Cursor<String> cursor = redis.scan(ScanOptions.scanOptions().match(pattern).count(200).build())) {
                List<String> batch = new ArrayList<>();
                while (cursor.hasNext()) {
                    String key = cursor.next();
                    if (key.startsWith("agent:trace:task:") && !key.endsWith(":goals")) {
                        String traceId = redis.opsForValue().get(key);
                        if (traceId != null) batch.add("agent:trace:" + traceId);
                    }
                    batch.add(key);
                    if (batch.size() >= 200) {
                        redis.delete(batch);
                        batch.clear();
                    }
                }
                if (!batch.isEmpty()) redis.delete(batch);
            }
        }
        for (String pattern : List.of("analysis:context-owner:*", "analysis:completed:*")) {
            try (Cursor<String> cursor = redis.scan(ScanOptions.scanOptions().match(pattern).count(200).build())) {
                while (cursor.hasNext()) {
                    redis.execute(DELETE_IF_OWNER, List.of(cursor.next()), mediaId.toString());
                }
            }
        }
        telemetry.deleteTask(mediaId);
    }
}
