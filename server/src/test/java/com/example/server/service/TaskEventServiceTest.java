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

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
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

    @RestController
    static class EventController {
        private final TaskEventService events;
        private final Map<AnalysisMode, TaskEvent> current = new ConcurrentHashMap<>();
        EventController(TaskEventService events) { this.events = events; }
        void completion(AnalysisMode mode, String body, long version) {
            current.put(mode, TaskEvent.of(TaskStatus.completed(body)
                    .project(TaskStage.COMPLETED, null, null, version), null));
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
