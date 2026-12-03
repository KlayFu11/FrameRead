package com.example.server.service;

import com.example.server.dto.AnalysisMode;
import com.example.server.dto.TaskEvent;
import com.example.server.dto.TaskStatus;
import com.example.server.dto.TaskStage;
import com.example.server.utils.AnalysisTaskKeys;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

/** 后端阶段变化发布到这里，SSE 订阅者只关心事件，不反向依赖业务服务。 */
@Service
public class TaskEventService implements MessageListener {

    public static final String ANALYSIS = "analysis";
    public static final String TRANSCRIPTION = "transcription";
    public static final String REDIS_CHANNEL = "frameread:task-events";

    private static final Logger log = LoggerFactory.getLogger(TaskEventService.class);
    private static final long STREAM_TIMEOUT_MS = 30 * 60 * 1000L;

    private final ConcurrentHashMap<String, CopyOnWriteArrayList<Subscription>> subscribers =
            new ConcurrentHashMap<>();
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final MediaLifecycleService lifecycle;

    public TaskEventService(StringRedisTemplate redisTemplate, ObjectMapper objectMapper,
                            MediaLifecycleService lifecycle) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.lifecycle = lifecycle;
    }

    public SseEmitter subscribe(Long mediaId,
                                String type,
                                String goal,
                                TaskStatus initialStatus,
                                TaskStage stage) {
        return subscribe(mediaId, type, goal, AnalysisMode.GENERAL, initialStatus, stage);
    }

    public SseEmitter subscribe(Long mediaId,
                                String type,
                                String goal,
                                AnalysisMode mode,
                                TaskStatus initialStatus,
                                TaskStage stage) {
        return subscribe(mediaId, type, goal, mode, () -> TaskEvent.of(initialStatus, stage));
    }

    /** Register before querying state so completion during the query cannot fall into a gap. */
    public SseEmitter subscribe(Long mediaId, String type, String goal, AnalysisMode mode,
                                Supplier<TaskEvent> initialEvent) {
        lifecycle.requireActive(mediaId);
        String key = key(mediaId, type, goal, mode);
        SseEmitter emitter = new SseEmitter(STREAM_TIMEOUT_MS);
        Subscription subscription = new Subscription(mediaId, emitter, ANALYSIS.equals(type) ? initialEvent : null);
        emitter.onCompletion(() -> remove(key, subscription));
        emitter.onTimeout(() -> remove(key, subscription));
        emitter.onError(error -> remove(key, subscription));
        // Registration and removal must use the same per-key map operation. Otherwise the last
        // disconnect can remove an empty list between computeIfAbsent and add, orphaning this stream.
        subscribers.compute(key, (ignored, emitters) -> {
            CopyOnWriteArrayList<Subscription> current =
                    emitters == null ? new CopyOnWriteArrayList<>() : emitters;
            current.add(subscription);
            return current;
        });
        try {
            send(key, subscription, initialEvent.get(), true);
        } catch (RuntimeException error) {
            remove(key, subscription);
            emitter.completeWithError(error);
            throw error;
        }
        return emitter;
    }

    public void publishAnalysis(Long mediaId, String goal, TaskStatus status, TaskStage stage) {
        publishAnalysis(mediaId, goal, AnalysisMode.GENERAL, status, stage);
    }

    public void publishAnalysis(Long mediaId,
                                String goal,
                                AnalysisMode mode,
                                TaskStatus status,
                                TaskStage stage) {
        signalAnalysis(mediaId, goal, mode);
    }

    public void signalAnalysis(Long mediaId, String goal, AnalysisMode mode) {
        String key = key(mediaId, ANALYSIS, goal, mode);
        try {
            publish(key, null);
        } catch (RuntimeException error) {
            log.warn("analysis_notification_failed key={}", key, error);
        }
    }

    public void publishTranscription(Long mediaId, TaskStatus status, TaskStage stage) {
        publish(key(mediaId, TRANSCRIPTION, "", AnalysisMode.GENERAL), TaskEvent.of(status, stage));
    }

    private void publish(String key, TaskEvent event) {
        if (!lifecycle.isActive(mediaId(key))) return;
        try {
            var notification = objectMapper.createObjectNode().put("key", key);
            if (event != null) notification.set("event", objectMapper.valueToTree(event));
            String payload = notification.toString();
            Long receivers = redisTemplate.convertAndSend(REDIS_CHANNEL, payload);
            if (receivers == null || receivers == 0) publishLocal(key, event);
        } catch (RuntimeException e) {
            log.warn("task_event_redis_publish_failed key={}", key, e);
            publishLocal(key, event);
        }
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        try {
            JsonNode payload = objectMapper.readTree(message.getBody());
            if (payload.has("deletedMediaId")) {
                closeLocal(payload.path("deletedMediaId").asLong());
                return;
            }
            String key = payload.path("key").asText();
            TaskEvent event = key.startsWith(ANALYSIS + ":") ? null
                    : objectMapper.treeToValue(payload.path("event"), TaskEvent.class);
            publishLocal(key, event);
        } catch (Exception e) {
            log.warn("task_event_redis_message_invalid", e);
        }
    }

    private void publishLocal(String key, TaskEvent event) {
        List<Subscription> emitters = subscribers.get(key);
        if (emitters == null) return;
        if (key.startsWith(ANALYSIS + ":")) {
            var projection = emitters.stream().findFirst().map(subscription -> subscription.projection).orElse(null);
            if (projection == null) return;
            event = projection.get();
        }
        TaskEvent current = event;
        if (current != null) emitters.forEach(subscription -> send(key, subscription, current, false));
    }

    private void send(String key, Subscription subscription, TaskEvent event, boolean initial) {
        synchronized (subscription) {
            if (subscription.closed) return;
            // 旧通知即使投影版本已过时，也必须先回查媒体有效性，否则删除事件会被版本过滤吞掉。
            if (!lifecycle.isActive(subscription.mediaId)) {
                closeDeleted(key, subscription);
                return;
            }
            if (subscription.projection != null) {
                if (event.version() <= subscription.version) return;
                subscription.version = event.version();
            } else if (initial && subscription.liveEventDelivered) return;
            if (!initial) subscription.liveEventDelivered = true;
            try {
                subscription.emitter.send(SseEmitter.event().name("task-status").data(event));
                if (event.terminal()) {
                    remove(key, subscription);
                    subscription.emitter.complete();
                }
            } catch (IOException | RuntimeException e) {
                remove(key, subscription);
                subscription.emitter.completeWithError(e);
                log.debug("task_event_stream_closed key={}", key);
            }
        }
    }

    private void remove(String key, Subscription subscription) {
        synchronized (subscription) {
            subscription.closed = true;
            subscribers.computeIfPresent(key, (ignored, emitters) -> {
                emitters.remove(subscription);
                return emitters.isEmpty() ? null : emitters;
            });
        }
    }

    private static final class Subscription {
        private final Long mediaId;
        private final SseEmitter emitter;
        private final Supplier<TaskEvent> projection;
        private long version = -1;
        private boolean liveEventDelivered;
        private boolean closed;

        private Subscription(Long mediaId, SseEmitter emitter, Supplier<TaskEvent> projection) {
            this.mediaId = mediaId;
            this.emitter = emitter;
            this.projection = projection;
        }
    }

    public void closeMedia(Long mediaId) {
        closeLocal(mediaId);
        try {
            redisTemplate.convertAndSend(REDIS_CHANNEL,
                    objectMapper.createObjectNode().put("deletedMediaId", mediaId).toString());
        } catch (RuntimeException e) {
            log.warn("media_deleted_event_publish_failed mediaId={}", mediaId, e);
        }
    }

    private void closeLocal(Long mediaId) {
        subscribers.forEach((key, subscriptions) -> subscriptions.forEach(subscription -> {
            if (mediaId.equals(subscription.mediaId)) closeDeleted(key, subscription);
        }));
    }

    private void closeDeleted(String key, Subscription subscription) {
        synchronized (subscription) {
            if (subscription.closed) return;
            try {
                subscription.emitter.send(SseEmitter.event().name("media_deleted").data(""));
                subscription.emitter.complete();
            } catch (IOException | RuntimeException e) {
                subscription.emitter.completeWithError(e);
            } finally {
                remove(key, subscription);
            }
        }
    }

    private Long mediaId(String key) {
        return Long.valueOf(key.split(":", 3)[1]);
    }

    private String key(Long mediaId, String type, String goal, AnalysisMode mode) {
        String suffix = ANALYSIS.equals(type)
                ? AnalysisTaskKeys.goalDigest(goal, mode)
                : "default";
        return type + ":" + mediaId + ":" + suffix;
    }
}
