package com.example.server.service;

import com.example.server.dto.AnalysisMode;
import com.example.server.dto.TaskStage;
import com.example.server.dto.TaskStatus;
import com.example.server.dto.TaskEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

class TaskEventServiceTest {
    @Test
    void completionDuringInitialSnapshotIsDeliveredAndCannotBeOverwrittenByStaleSnapshot() throws Exception {
        TaskEventService events = activeEvents();
        var mvc = MockMvcBuilders.standaloneSetup(new EventController(events)).build();
        MvcResult result = mvc.perform(get("/racing-events")).andReturn();
        mvc.perform(asyncDispatch(result));
        String body = result.getResponse().getContentAsString();
        assertTrue(body.contains("fresh completion"));
        assertFalse(body.contains("stale processing"));
    }

    @Test
    void completedSubscriberDoesNotRemoveAReopenedOrDifferentModeStream() throws Exception {
        TaskEventService events = activeEvents();
        var controller = new EventController(events);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        MvcResult first = mvc.perform(get("/events").param("mode", "GENERAL")).andReturn();
        MvcResult learning = mvc.perform(get("/events").param("mode", "LEARNING")).andReturn();
        controller.completion(AnalysisMode.GENERAL, "first result", 1);
        mvc.perform(asyncDispatch(first));
        assertFalse(learning.getResponse().getContentAsString().contains("first result"));

        MvcResult reopened = mvc.perform(get("/events").param("mode", "GENERAL")).andReturn();
        controller.completion(AnalysisMode.GENERAL, "second result", 3);
        mvc.perform(asyncDispatch(reopened));
        assertTrue(reopened.getResponse().getContentAsString().contains("second result"));
        controller.completion(AnalysisMode.LEARNING, "learning result", 1);
        mvc.perform(asyncDispatch(learning));
        assertTrue(learning.getResponse().getContentAsString().contains("learning result"));
    }

    @Test
    void deletionClosesConnectedStreamsAndSuppressesLateResult() throws Exception {
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        when(lifecycle.isActive(7L)).thenReturn(true);
        TaskEventService events = new TaskEventService(mock(StringRedisTemplate.class), new ObjectMapper(), lifecycle);
        var mvc = MockMvcBuilders.standaloneSetup(new EventController(events)).build();
        MvcResult stream = mvc.perform(get("/events").param("mode", "GENERAL")).andReturn();

        when(lifecycle.isActive(7L)).thenReturn(false);
        events.closeMedia(7L);
        events.publishAnalysis(7L, "goal", TaskStatus.completed("late secret"), TaskStage.COMPLETED);

        mvc.perform(asyncDispatch(stream));
        String body = stream.getResponse().getContentAsString();
        assertTrue(body.contains("media_deleted"));
        assertFalse(body.contains("late secret"));
    }

    private TaskEventService activeEvents() {
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        when(lifecycle.isActive(7L)).thenReturn(true);
        return new TaskEventService(mock(StringRedisTemplate.class), new ObjectMapper(), lifecycle);
    }

    @Test
    void queuedRedisResultRechecksValidityBeforeSending() throws Exception {
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        when(lifecycle.isActive(7L)).thenReturn(true);
        ObjectMapper json = new ObjectMapper();
        TaskEventService events = new TaskEventService(mock(StringRedisTemplate.class), json, lifecycle);
        var mvc = MockMvcBuilders.standaloneSetup(new EventController(events)).build();
        MvcResult stream = mvc.perform(get("/events").param("mode", "GENERAL")).andReturn();
        String key = "analysis:7:" + com.example.server.utils.AnalysisTaskKeys.goalDigest("goal", AnalysisMode.GENERAL);
        byte[] payload = json.createObjectNode().put("key", key)
                .set("event", json.valueToTree(TaskEvent.of(TaskStatus.completed("queued secret"), TaskStage.COMPLETED)))
                .toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);

        when(lifecycle.isActive(7L)).thenReturn(false);
        org.springframework.data.redis.connection.Message message = mock(org.springframework.data.redis.connection.Message.class);
        when(message.getBody()).thenReturn(payload);
        events.onMessage(message, null);

        mvc.perform(asyncDispatch(stream));
        assertTrue(stream.getResponse().getContentAsString().contains("media_deleted"));
        assertFalse(stream.getResponse().getContentAsString().contains("queued secret"));
    }

    @Test
    void publishLocalChecksLifecycleOnceForMultipleSubscribers() throws Exception {
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        when(lifecycle.isActive(7L)).thenReturn(true);
        ObjectMapper json = new ObjectMapper();
        TaskEventService events = new TaskEventService(mock(StringRedisTemplate.class), json, lifecycle);
        var controller = new EventController(events);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();

        MvcResult first = mvc.perform(get("/events").param("mode", "GENERAL")).andReturn();
        MvcResult second = mvc.perform(get("/events").param("mode", "GENERAL")).andReturn();
        MvcResult third = mvc.perform(get("/events").param("mode", "GENERAL")).andReturn();
        clearInvocations(lifecycle);

        controller.setCurrent(AnalysisMode.GENERAL, "shared completion", 2);
        String key = "analysis:7:" + com.example.server.utils.AnalysisTaskKeys.goalDigest("goal", AnalysisMode.GENERAL);
        byte[] payload = json.createObjectNode().put("key", key)
                .toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        org.springframework.data.redis.connection.Message message =
                mock(org.springframework.data.redis.connection.Message.class);
        when(message.getBody()).thenReturn(payload);

        events.onMessage(message, null);

        verify(lifecycle, times(1)).isActive(7L);
        mvc.perform(asyncDispatch(first));
        mvc.perform(asyncDispatch(second));
        mvc.perform(asyncDispatch(third));
        assertTrue(first.getResponse().getContentAsString().contains("shared completion"));
        assertTrue(second.getResponse().getContentAsString().contains("shared completion"));
        assertTrue(third.getResponse().getContentAsString().contains("shared completion"));
    }

    @Test
    void ioExceptionDuringSendRemovesSubscriberAndCompletesSilentlyWithoutError() throws Exception {
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        when(lifecycle.isActive(7L)).thenReturn(true);
        ObjectMapper json = new ObjectMapper();
        SseEmitter emitter = mock(SseEmitter.class);
        doNothing()
                .doThrow(new IOException("broken pipe"))
                .when(emitter).send(any(SseEmitter.SseEventBuilder.class));

        TaskEventService events = new TaskEventService(mock(StringRedisTemplate.class), json, lifecycle) {
            @Override
            SseEmitter newEmitter() {
                return emitter;
            }
        };

        var current = new java.util.concurrent.atomic.AtomicReference<>(
                TaskEvent.of(TaskStatus.of(TaskStatus.State.PROCESSING, "running").project(TaskStage.CONSUMING, null, null, 1), null));
        events.subscribe(7L, TaskEventService.ANALYSIS, "goal", AnalysisMode.GENERAL, current::get);

        current.set(TaskEvent.of(TaskStatus.completed("done").project(TaskStage.COMPLETED, null, null, 2), null));
        String key = "analysis:7:" + com.example.server.utils.AnalysisTaskKeys.goalDigest("goal", AnalysisMode.GENERAL);
        byte[] payload = json.createObjectNode().put("key", key)
                .toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        org.springframework.data.redis.connection.Message message =
                mock(org.springframework.data.redis.connection.Message.class);
        when(message.getBody()).thenReturn(payload);

        events.onMessage(message, null);
        // 第二次广播验证订阅已被移除，不会再尝试写入已断开的 emitter。
        current.set(TaskEvent.of(TaskStatus.completed("done-again").project(TaskStage.COMPLETED, null, null, 3), null));
        events.onMessage(message, null);

        verify(emitter, times(2)).send(any(SseEmitter.SseEventBuilder.class));
        verify(emitter, times(1)).complete();
        verify(emitter, never()).completeWithError(any());
    }

    @Test
    void rejectedCloseDeletedDispatchStillRemovesAndCompletesSubscriber() throws Exception {
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        when(lifecycle.isActive(7L)).thenReturn(true);
        ObjectMapper json = new ObjectMapper();
        SseEmitter emitter = mock(SseEmitter.class);
        java.util.concurrent.Executor rejectingExecutor = task -> {
            throw new java.util.concurrent.RejectedExecutionException("queue full");
        };

        TaskEventService events = new TaskEventService(
                mock(StringRedisTemplate.class), json, lifecycle, rejectingExecutor) {
            @Override
            SseEmitter newEmitter() {
                return emitter;
            }
        };

        var current = new java.util.concurrent.atomic.AtomicReference<>(
                TaskEvent.of(TaskStatus.of(TaskStatus.State.PROCESSING, "running").project(TaskStage.CONSUMING, null, null, 1), null));
        events.subscribe(7L, TaskEventService.ANALYSIS, "goal", AnalysisMode.GENERAL, current::get);

        // 模拟队列满导致 closeDeleted 分发被拒：兜底回调必须移除订阅并静默 complete，防止泄漏。
        assertDoesNotThrow(() -> events.closeMedia(7L));
        verify(emitter, times(1)).complete();
        verify(emitter, never()).completeWithError(any());
        // 再次广播时应不再触发任何 isActive 校验（订阅已从 map 彻底移除）。
        reset(lifecycle);
        String key = "analysis:7:" + com.example.server.utils.AnalysisTaskKeys.goalDigest("goal", AnalysisMode.GENERAL);
        byte[] payload = json.createObjectNode().put("key", key)
                .toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        org.springframework.data.redis.connection.Message message =
                mock(org.springframework.data.redis.connection.Message.class);
        when(message.getBody()).thenReturn(payload);
        events.onMessage(message, null);
        verify(lifecycle, never()).isActive(any());
    }

    @RestController
    static class EventController {
        private final TaskEventService events;
        private final Map<AnalysisMode, TaskEvent> current = new ConcurrentHashMap<>();
        EventController(TaskEventService events) { this.events = events; }
        void setCurrent(AnalysisMode mode, String body, long version) {
            current.put(mode, TaskEvent.of(TaskStatus.completed(body)
                    .project(TaskStage.COMPLETED, null, null, version), null));
        }
        void completion(AnalysisMode mode, String body, long version) {
            setCurrent(mode, body, version);
            events.signalAnalysis(7L, "goal", mode);
        }
        @GetMapping(value = "/racing-events", produces = "text/event-stream")
        SseEmitter racingEvents() {
            var initialRead = new AtomicBoolean(true);
            return events.subscribe(7L, TaskEventService.ANALYSIS, "goal", AnalysisMode.GENERAL, () -> {
                if (initialRead.getAndSet(false)) {
                    completion(AnalysisMode.GENERAL, "fresh completion", 2);
                    return TaskEvent.of(TaskStatus.of(TaskStatus.State.PROCESSING, "stale processing"), TaskStage.CONSUMING);
                }
                return current.get(AnalysisMode.GENERAL);
            });
        }
        @GetMapping(value = "/events", produces = "text/event-stream")
        SseEmitter events(@RequestParam AnalysisMode mode) {
            current.put(mode, TaskEvent.of(TaskStatus.of(TaskStatus.State.PROCESSING, "running"), TaskStage.CONSUMING));
            return events.subscribe(7L, TaskEventService.ANALYSIS, "goal", mode, () -> current.get(mode));
        }
    }
}
