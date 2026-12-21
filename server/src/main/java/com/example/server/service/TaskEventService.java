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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/** 后端阶段变化发布到这里，SSE 订阅者只关心事件，不反向依赖业务服务。 */
@Service
public class TaskEventService implements MessageListener {

    public static final String ANALYSIS = "analysis";
    public static final String TRANSCRIPTION = "transcription";
    public static final String REDIS_CHANNEL = "frameread:task-events";

    private static final Logger log = LoggerFactory.getLogger(TaskEventService.class);
    private static final long STREAM_TIMEOUT_MS = 30 * 60 * 1000L;
    private static final int MAX_PENDING_EVENTS = 16;

    private final ConcurrentHashMap<String, CopyOnWriteArrayList<Subscription>> subscribers =
            new ConcurrentHashMap<>();
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final MediaLifecycleService lifecycle;
    private final Executor sseDispatchExecutor;

    public TaskEventService(StringRedisTemplate redisTemplate, ObjectMapper objectMapper,
                            MediaLifecycleService lifecycle) {
        this(redisTemplate, objectMapper, lifecycle, Runnable::run);
    }

    @Autowired
    public TaskEventService(StringRedisTemplate redisTemplate, ObjectMapper objectMapper,
                            MediaLifecycleService lifecycle,
                            @Qualifier("sseDispatchExecutor") Executor sseDispatchExecutor) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.lifecycle = lifecycle;
        this.sseDispatchExecutor = sseDispatchExecutor == null ? Runnable::run : sseDispatchExecutor;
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
        SseEmitter emitter = newEmitter();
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
            TaskEvent snapshot = initialEvent.get();
            if (!lifecycle.isActive(mediaId)) {
                enqueueDeleted(key, subscription, true);
            } else if (snapshot != null) {
                enqueue(key, subscription, snapshot, true);
            }
        } catch (RuntimeException error) {
            remove(key, subscription);
            safeCompleteWithError(emitter, error);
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
        if (emitters == null || emitters.isEmpty()) return;
        Subscription first = emitters.stream().findFirst().orElse(null);
        if (first == null) return;
        // 每次本地广播入口仅校验一次媒体有效性，避免多订阅者按连接数重复回查。
        if (!lifecycle.isActive(first.mediaId)) {
            emitters.forEach(subscription -> enqueueDeleted(key, subscription, false));
            return;
        }
        TaskEvent current = event;
        if (key.startsWith(ANALYSIS + ":")) {
            var projection = first.projection;
            if (projection == null) return;
            current = projection.get();
        }
        if (current == null) return;
        TaskEvent resolved = current;
        emitters.forEach(subscription -> enqueue(key, subscription, resolved, false));
    }

    // 只在队列操作时持锁。发送和关闭都可能等待 Servlet 写锁，不能在入队线程抢占它。
    private void enqueue(String key, Subscription subscription, TaskEvent event, boolean initial) {
        synchronized (subscription.pending) {
            if (subscription.closed) return;
            if (subscription.pending.size() >= MAX_PENDING_EVENTS) {
                subscription.overflow = true;
            } else {
                subscription.pending.addLast(new PendingEvent(event, initial));
            }
            if (subscription.scheduled) return;
            subscription.scheduled = true;
        }
        scheduleDrain(key, subscription, initial);
    }

    private void enqueueDeleted(String key, Subscription subscription, boolean synchronous) {
        synchronized (subscription.pending) {
            if (subscription.closed) return;
            subscription.deleted = true;
            if (subscription.scheduled) return;
            subscription.scheduled = true;
        }
        scheduleDrain(key, subscription, synchronous);
    }

    private void scheduleDrain(String key, Subscription subscription, boolean synchronous) {
        if (synchronous) {
            drain(key, subscription);
            return;
        }
        try {
            sseDispatchExecutor.execute(() -> drain(key, subscription));
        } catch (RuntimeException rejected) {
            remove(key, subscription);
            safeComplete(subscription.emitter);
            log.warn("task_event_sse_dispatch_failed", rejected);
        }
    }

    private void drain(String key, Subscription subscription) {
        while (!subscription.closed) {
            PendingEvent item;
            boolean deleted;
            synchronized (subscription.pending) {
                deleted = subscription.deleted;
                item = deleted || subscription.overflow ? null : subscription.pending.pollFirst();
                if (item == null && !deleted && !subscription.overflow) {
                    subscription.scheduled = false;
                    return;
                }
            }
            if (subscription.closed) return;
            try {
                if (deleted) {
                    subscription.emitter.send(SseEmitter.event().name("media_deleted").data(""));
                } else if (item != null) {
                    TaskEvent event = item.event();
                    // 重启转写时快照可能仍是上一轮失败，已完成的转写结果则可直接复用。
                    if (subscription.projection == null && item.initial() && subscription.liveEventDelivered
                            && event.state() != TaskStatus.State.COMPLETED) continue;
                    long version = subscription.projection != null ? event.version() : switch (event.state()) {
                        case NOT_STARTED -> 0;
                        case QUEUED -> 1;
                        case PROCESSING -> 2;
                        case COMPLETED, FAILED -> 3;
                    };
                    if (version <= subscription.version) continue;
                    subscription.version = version;
                    subscription.emitter.send(SseEmitter.event().name("task-status").data(event));
                    if (!item.initial()) subscription.liveEventDelivered = true;
                    if (!event.terminal()) continue;
                }
                // 终态、删除或积压超限都断开连接，客户端可回查持久状态。
                remove(key, subscription);
                safeComplete(subscription.emitter);
            } catch (IOException | RuntimeException e) {
                remove(key, subscription);
                if (isClientDisconnect(e)) safeComplete(subscription.emitter);
                else safeCompleteWithError(subscription.emitter, e);
                log.debug("task_event_stream_closed key={}", key, e);
            }
        }
    }

    private void remove(String key, Subscription subscription) {
        subscription.closed = true;
        synchronized (subscription.pending) {
            subscription.pending.clear();
        }
        subscribers.computeIfPresent(key, (ignored, emitters) -> {
            emitters.remove(subscription);
            return emitters.isEmpty() ? null : emitters;
        });
    }

    private record PendingEvent(TaskEvent event, boolean initial) {}

    private static final class Subscription {
        private final Long mediaId;
        private final SseEmitter emitter;
        private final Supplier<TaskEvent> projection;
        private long version = -1;
        private final ArrayDeque<PendingEvent> pending = new ArrayDeque<>();
        private boolean liveEventDelivered;
        private boolean scheduled;
        private boolean deleted;
        private boolean overflow;
        private volatile boolean closed;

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
            if (mediaId.equals(subscription.mediaId)) {
                enqueueDeleted(key, subscription, false);
            }
        }));
    }

    SseEmitter newEmitter() {
        return new SseEmitter(STREAM_TIMEOUT_MS);
    }

    private void safeCompleteWithError(SseEmitter emitter, Throwable error) {
        try {
            emitter.completeWithError(error);
        } catch (RuntimeException ignored) {
            // Servlet 已并发关闭。
        }
    }

    private void safeComplete(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (RuntimeException ignored) {
            // 客户端已断开或异步上下文已结束时静默收尾，避免二次抛错污染日志。
        }
    }

    private boolean isClientDisconnect(Throwable error) {
        Throwable current = error;
        for (int depth = 0; current != null && depth < 8; depth++) {
            if (current instanceof IOException || current instanceof IllegalStateException) {
                return true;
            }
            if (current.getCause() == current) break;
            current = current.getCause();
        }
        return false;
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
