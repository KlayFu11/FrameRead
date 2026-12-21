package com.example.server.service;

import com.example.server.dto.AnalysisMode;
import com.example.server.dto.TaskStage;
import com.example.server.dto.TaskStatus;
import com.example.server.dto.TaskEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

class TaskEventServiceTest {
    private final SseEmitter stream = mock(SseEmitter.class);
    private final MediaLifecycleService media = mock(MediaLifecycleService.class);

    private TaskEventService transcription(Executor executor) {
        when(media.isActive(7L)).thenReturn(true);
        return new TaskEventService(mock(StringRedisTemplate.class), new ObjectMapper(), media, executor) {
            @Override
            SseEmitter newEmitter() {
                return stream;
            }
        };
    }

    private void open(TaskEventService events) {
        events.subscribe(7L, TaskEventService.TRANSCRIPTION, "",
                TaskStatus.of(TaskStatus.State.NOT_STARTED, ""), TaskStage.TRANSCRIPTION);
    }

    private void publish(TaskEventService events, TaskStatus.State state) {
        events.publishTranscription(7L, TaskStatus.of(state, ""), TaskStage.TRANSCRIPTION);
    }

    private List<SseEmitter.SseEventBuilder> sentEvents(int count) throws IOException {
        var sent = ArgumentCaptor.forClass(SseEmitter.SseEventBuilder.class);
        verify(stream, times(count)).send(sent.capture());
        return sent.getAllValues();
    }

    private void assertStates(TaskStatus.State... expected) throws IOException {
        var states = sentEvents(expected.length).stream().flatMap(builder -> builder.build().stream())
                .map(item -> item.getData()).filter(TaskEvent.class::isInstance)
                .map(TaskEvent.class::cast).map(TaskEvent::state).toList();
        assertEquals(List.of(expected), states);
    }

    private void assertDeleted(SseEmitter.SseEventBuilder builder) {
        assertTrue(builder.build().stream().anyMatch(item ->
                item.getData() instanceof String text && text.startsWith("event:media_deleted\n")));
    }

    @Test
    void deletionDuringInitialQueryDoesNotDependOnExecutorCapacity() throws Exception {
        var events = transcription(task -> { throw new java.util.concurrent.RejectedExecutionException(); });
        when(media.isActive(7L)).thenReturn(false);
        open(events);
        assertDeleted(sentEvents(1).getFirst());
        verify(stream).complete();
    }

    @Test
    void nullSnapshotKeepsActiveSubscriptionOpen() throws Exception {
        var events = transcription(Runnable::run);
        events.subscribe(7L, TaskEventService.TRANSCRIPTION, "", AnalysisMode.GENERAL, () -> null);
        verify(stream, never()).complete();
        publish(events, TaskStatus.State.COMPLETED);
        assertStates(TaskStatus.State.COMPLETED);
        verify(stream).complete();
    }

    @Test
    void previousFailureCannotCloseRestartedTranscription() throws Exception {
        var events = transcription(Runnable::run);
        events.subscribe(7L, TaskEventService.TRANSCRIPTION, "", AnalysisMode.GENERAL, () -> {
            publish(events, TaskStatus.State.QUEUED);
            publish(events, TaskStatus.State.PROCESSING);
            return TaskEvent.of(TaskStatus.of(TaskStatus.State.FAILED, "previous attempt"), TaskStage.FAILED);
        });
        verify(stream, never()).complete();
        publish(events, TaskStatus.State.COMPLETED);
        assertStates(TaskStatus.State.QUEUED, TaskStatus.State.PROCESSING, TaskStatus.State.COMPLETED);
        verify(stream).complete();
    }

    @Test
    void rejectedTerminalClosesAndDetachesStream() throws Exception {
        try (var pool = Executors.newSingleThreadExecutor()) {
            var events = transcription(pool);
            open(events);
            pool.shutdown();
            publish(events, TaskStatus.State.COMPLETED);
            verify(stream).complete();
            clearInvocations(media);
            publish(events, TaskStatus.State.PROCESSING);
            verify(media, times(1)).isActive(7L);
            verify(stream, times(1)).send(any(SseEmitter.SseEventBuilder.class));
        }
    }

    @Test
    void backlogOverflowClosesStreamWithoutFillingSharedQueue() throws Exception {
        var tasks = new ArrayBlockingQueue<Runnable>(1);
        var events = transcription(tasks::add);
        open(events);
        for (int i = 0; i < 32; i++) publish(events, TaskStatus.State.PROCESSING);
        verify(stream, never()).complete();
        tasks.remove().run();
        verify(stream).complete();
        verify(stream, times(1)).send(any(SseEmitter.SseEventBuilder.class));
        publish(events, TaskStatus.State.COMPLETED);
        assertTrue(tasks.isEmpty());
    }

    @Test
    void saturatedPoolAndBlockedSendDoNotBlockDeletion() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1));
             var caller = Executors.newSingleThreadExecutor()) {
            var events = transcription(pool);
            open(events);
            doAnswer(call -> {
                entered.countDown();
                release.await();
                return null;
            }).when(stream).send(any(SseEmitter.SseEventBuilder.class));
            try {
                publish(events, TaskStatus.State.PROCESSING);
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                pool.execute(() -> {});
                caller.submit(() -> events.closeMedia(7L)).get(2, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        }
        assertDeleted(sentEvents(3).getLast());
        verify(stream).complete();
    }

    @Test
    void oneWorkerDrainsTranscriptionInOrderEvenWhenLaterNotificationsRace() throws Exception {
        var states = new java.util.concurrent.CopyOnWriteArrayList<TaskStatus.State>();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var pool = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1))) {
            var events = transcription(pool);
            open(events);
            doAnswer(call -> {
                SseEmitter.SseEventBuilder builder = call.getArgument(0);
                var event = builder.build().stream().map(item -> item.getData())
                        .filter(TaskEvent.class::isInstance).map(TaskEvent.class::cast).findFirst().orElseThrow();
                states.add(event.state());
                entered.countDown();
                release.await();
                return null;
            }).when(stream).send(any(SseEmitter.SseEventBuilder.class));
            try {
                publish(events, TaskStatus.State.QUEUED);
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                publish(events, TaskStatus.State.PROCESSING);
                publish(events, TaskStatus.State.QUEUED);
                publish(events, TaskStatus.State.COMPLETED);
                assertEquals(1, pool.getTaskCount());
            } finally {
                release.countDown();
            }
        }
        assertEquals(java.util.List.of(TaskStatus.State.QUEUED, TaskStatus.State.PROCESSING,
                TaskStatus.State.COMPLETED), states);
        verify(stream).complete();
    }

    @Test
    void disconnectsAndConcurrentCompletionDoNotEscape() throws Exception {
        for (Exception failure : java.util.List.of(new AsyncRequestNotUsableException("closed"),
                new RuntimeException(new IOException("broken pipe")), new IllegalStateException("closed"))) {
            reset(stream);
            var events = transcription(Runnable::run);
            doThrow(failure).when(stream).send(any(SseEmitter.SseEventBuilder.class));
            assertDoesNotThrow(() -> open(events));
            verify(stream).complete();
            verify(stream, never()).completeWithError(any());
        }
        reset(stream);
        var events = transcription(Runnable::run);
        var failure = new IllegalArgumentException("serialization failed");
        doThrow(failure).when(stream).send(any(SseEmitter.SseEventBuilder.class));
        doThrow(new IllegalStateException("closed")).when(stream).completeWithError(failure);
        assertDoesNotThrow(() -> open(events));
        verify(stream).completeWithError(failure);
    }

    @Test
    void transcriptionNeverRegressesOrLosesTerminalSnapshot() throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            var events = transcription(pool);
            var delivered = new CountDownLatch(1);
            doAnswer(call -> {
                delivered.countDown();
                return null;
            }).when(stream).send(any(SseEmitter.SseEventBuilder.class));
            events.subscribe(7L, TaskEventService.TRANSCRIPTION, "", AnalysisMode.GENERAL, () -> {
                publish(events, TaskStatus.State.PROCESSING);
                assertDoesNotThrow(() -> assertTrue(delivered.await(3, TimeUnit.SECONDS)));
                publish(events, TaskStatus.State.QUEUED);
                return TaskEvent.of(TaskStatus.completed("done"), TaskStage.COMPLETED);
            });
        }
        verify(stream).complete();
        assertStates(TaskStatus.State.PROCESSING, TaskStatus.State.COMPLETED);
    }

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
