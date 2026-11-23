package com.example.server.consumer;

import com.example.server.dto.*;
import com.example.server.service.*;
import com.example.server.utils.AnalysisTaskKeys;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import java.util.List;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class VideoAnalysisConsumerTest {
    private final AiService ai = mock(AiService.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
    private final MediaService media = mock(MediaService.class);
    private final TaskEventService events = mock(TaskEventService.class);
    private final RocketMQTemplate mq = mock(RocketMQTemplate.class);
    private final FailedAnalysisTaskService failed = mock(FailedAnalysisTaskService.class);
    private final RLock lock = mock(RLock.class);
    private final RedissonClient redisson = mock(RedissonClient.class);
    private final FixedMaterialStore materials = mock(FixedMaterialStore.class);
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final FixedMaterialStore.Execution permit = new FixedMaterialStore.Execution(
            7L, "scope", "admission", "execution", System.currentTimeMillis() + 3600000);
    private VideoAnalysisConsumer consumer;

    @BeforeEach void setUp() throws Exception {
        when(redisson.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(0, 120, TimeUnit.SECONDS)).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);
        when(lock.isHeldByThread(anyLong())).thenReturn(true);
        when(lock.tryLockAsync(eq(0L), eq(120L), eq(TimeUnit.SECONDS), anyLong()))
                .thenReturn(new org.redisson.misc.CompletableFutureWrapper<>(true));
        when(lock.unlockAsync(anyLong()))
                .thenReturn(new org.redisson.misc.CompletableFutureWrapper<>((Void) null));
        when(redis.opsForValue()).thenReturn(values);
        when(values.increment(anyString())).thenReturn(1L);
        when(media.exists(7L)).thenReturn(true);
        when(materials.claimExecution(7L, "goal", AnalysisMode.GENERAL, "admission")).thenReturn(permit);
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        doAnswer(call -> { ((Runnable) call.getArgument(1)).run(); return null; })
                .when(lifecycle).writeRuntimeProjection(anyLong(), any());
        consumer = new VideoAnalysisConsumer(ai, redisson, redis, checkpoints, mq,
                failed, media, events, lifecycle, materials, "dead-letter");
    }

    private AnalysisTaskMsg message(String action) {
        AnalysisTaskMsg msg = new AnalysisTaskMsg(7L, action, "a".repeat(32), "goal");
        msg.setAdmissionId("admission"); return msg;
    }

    @Test void equalVideoHashDoesNotBypassCurrentMediaMaterials() {
        consumer.onMessage(message(AnalysisTaskMsg.START_ANALYSIS));
        verify(ai).asyncAnalyze(7L, "goal", AnalysisMode.GENERAL, permit);
        verify(ai, never()).reuseResult(anyLong(), anyLong(), any(), any());
        verify(values, never()).get(AnalysisTaskKeys.completed("a".repeat(32), AnalysisTaskKeys.goalDigest("goal")));
        verify(redisson, times(1)).getLock(anyString());
        verify(materials).finishExecution(permit); verify(lock).unlock();
    }

    @Test void targetContentionRetriesWithoutCountingContentFailure() throws Exception {
        when(lock.tryLock(0, 120, TimeUnit.SECONDS)).thenReturn(false);
        assertThrows(FixedMaterialStore.MaterialCoordinationException.class,
                () -> consumer.onMessage(message(AnalysisTaskMsg.START_ANALYSIS)));
        verifyNoInteractions(materials, ai, failed, mq);
        verify(values, never()).increment(anyString());
        verify(redis, never()).delete(anyCollection()); verify(lock, never()).unlock();
    }

    @Test void lostCoordinationLockCannotStartAnalysisOrConsumeContentBudget() {
        when(lock.isHeldByThread(anyLong())).thenReturn(false);
        assertThrows(FixedMaterialStore.MaterialCoordinationException.class,
                () -> consumer.onMessage(message(AnalysisTaskMsg.START_ANALYSIS)));
        verifyNoInteractions(ai, failed, mq);
        verify(values, never()).increment(anyString());
        verify(materials).releaseExecution(permit);
    }

    @Test void durableContentionDoesNotConsumeContentRetryBudget() {
        when(materials.claimExecution(anyLong(), anyString(), any(), anyString()))
                .thenThrow(new FixedMaterialStore.MaterialCoordinationException("EXECUTION_BUSY"));
        assertThrows(FixedMaterialStore.MaterialCoordinationException.class,
                () -> consumer.onMessage(message(AnalysisTaskMsg.START_ANALYSIS)));
        verifyNoInteractions(ai, failed, mq); verify(values, never()).increment(anyString());
        verify(redis, never()).delete(anyCollection()); verify(lock).unlock();
    }

    @Test void coordinationRedeliveriesHaveRoomBeyondTheContentFailureBudget() {
        var claims = new java.util.concurrent.atomic.AtomicInteger();
        when(materials.claimExecution(7L, "goal", AnalysisMode.GENERAL, "admission")).thenAnswer(call -> {
            if (claims.incrementAndGet() <= 4) throw new FixedMaterialStore.MaterialCoordinationException("EXECUTION_BUSY");
            return permit;
        });
        int maximumRedeliveries = VideoAnalysisConsumer.class
                .getAnnotation(org.apache.rocketmq.spring.annotation.RocketMQMessageListener.class).maxReconsumeTimes();
        boolean completed = false;
        for (int delivery = 0; delivery <= maximumRedeliveries; delivery++) {
            try {
                consumer.onMessage(message(AnalysisTaskMsg.START_ANALYSIS));
                completed = true;
                break;
            } catch (FixedMaterialStore.MaterialCoordinationException contention) {
                verifyNoInteractions(ai, failed, mq);
            }
        }
        assertTrue(completed, "协调争用不能按三次内容失败的预算提前进入 Broker DLQ");
        verify(ai).asyncAnalyze(7L, "goal", AnalysisMode.GENERAL, permit);
        verify(values, times(1)).increment(anyString());
    }

    @Test void mediaContentionReleasesExecutionForMqRedelivery() {
        doThrow(new FixedMaterialStore.MaterialCoordinationException("BUILD_BUSY"))
                .when(ai).asyncAnalyze(7L, "goal", AnalysisMode.GENERAL, permit);
        assertThrows(FixedMaterialStore.MaterialCoordinationException.class,
                () -> consumer.onMessage(message(AnalysisTaskMsg.START_ANALYSIS)));
        verify(values).decrement(AnalysisTaskKeys.attempts("media-7", AnalysisTaskKeys.goalDigest("goal")));
        verify(materials).releaseExecution(permit); verify(materials, never()).finishExecution(any());
        verifyNoInteractions(failed, mq);
    }

    @Test void deletionDuringAnalysisDiscardsFailureWithoutDeadLetter() {
        doAnswer(call -> { when(media.exists(7L)).thenReturn(false); throw new IllegalStateException("late"); })
                .when(ai).asyncAnalyze(7L, "goal", AnalysisMode.GENERAL, permit);
        assertDoesNotThrow(() -> consumer.onMessage(message(AnalysisTaskMsg.START_ANALYSIS)));
        verifyNoInteractions(mq, failed); verify(lock).unlock();
    }

    @Test void releasesBoundedLockEvenWhenRedisCleanupFails() {
        when(redis.delete(anyCollection())).thenThrow(new IllegalStateException("Redis unavailable"));
        assertDoesNotThrow(() -> consumer.onMessage(message(AnalysisTaskMsg.START_ANALYSIS)));
        verify(lock).unlock();
    }

    @Test void completedRevisionRedeliveryPublishesSavedResultWithoutRerunning() {
        AgentState result = new AgentState("goal", null,
                new AnalysisResult("result", List.of("done"), List.of(), List.of(), List.of()), null, 1);
        when(checkpoints.loadResult(7L, "goal", AnalysisMode.GENERAL)).thenReturn(result);
        assertDoesNotThrow(() -> consumer.onMessage(message(AnalysisTaskMsg.REVISE_ANALYSIS)));
        verify(events).publishAnalysis(eq(7L), eq("goal"), eq(AnalysisMode.GENERAL),
                argThat(status -> status.state() == TaskStatus.State.COMPLETED), eq(TaskStage.COMPLETED));
        verifyNoInteractions(ai, mq); verify(materials).finishExecution(permit);
    }

    @Test void staleAdmissionIsAckedWithoutClearingCurrentProjection() {
        when(materials.claimExecution(7L, "goal", AnalysisMode.GENERAL, "admission"))
                .thenThrow(new FixedMaterialStore.AuthorizationRejectedException("EXECUTION_NOT_ADMITTED"));

        assertDoesNotThrow(() -> consumer.onMessage(message(AnalysisTaskMsg.START_ANALYSIS)));

        verifyNoInteractions(ai, failed, mq, events);
        verify(materials, never()).releaseExecution(any());
        verify(materials, never()).finishExecution(any());
        verify(redis, never()).delete(anyCollection());
        verify(values, never()).increment(anyString());
        verify(lock).unlock();
    }

    @Test void finishedAdmissionMustBeConfirmedBeforeProjectionCleanup() {
        AgentState result = new AgentState("goal", null,
                new AnalysisResult("result", List.of("done"), List.of(), List.of(), List.of()), null, 1);
        when(materials.claimExecution(7L, "goal", AnalysisMode.GENERAL, "admission")).thenReturn(null);
        when(materials.isFinishedAdmission(7L, "goal", AnalysisMode.GENERAL, "admission"))
                .thenReturn(true);
        when(checkpoints.loadResult(7L, "goal", AnalysisMode.GENERAL)).thenReturn(result);

        assertDoesNotThrow(() -> consumer.onMessage(message(AnalysisTaskMsg.START_ANALYSIS)));

        verify(events).publishAnalysis(eq(7L), eq("goal"), eq(AnalysisMode.GENERAL),
                argThat(status -> status.state() == TaskStatus.State.COMPLETED), eq(TaskStage.COMPLETED));
        verify(redis).delete(anyCollection());
        verifyNoInteractions(ai, failed, mq);
        verify(lock).unlock();
    }

    @Test void unconfirmedEmptyClaimIsAckedWithoutProjectionCleanup() {
        when(materials.claimExecution(7L, "goal", AnalysisMode.GENERAL, "admission")).thenReturn(null);
        when(materials.isFinishedAdmission(7L, "goal", AnalysisMode.GENERAL, "admission"))
                .thenReturn(false);

        assertDoesNotThrow(() -> consumer.onMessage(message(AnalysisTaskMsg.START_ANALYSIS)));

        verifyNoInteractions(ai, failed, mq, events);
        verify(redis, never()).delete(anyCollection());
        verify(materials, never()).releaseExecution(any());
        verify(materials, never()).finishExecution(any());
        verify(lock).unlock();
    }

    @Test void revisionWithoutMarkerOrResultRetriesInsteadOfReportingSuccess() {
        assertThrows(IllegalStateException.class, () -> consumer.onMessage(message(AnalysisTaskMsg.REVISE_ANALYSIS)));
        verify(events, never()).publishAnalysis(anyLong(), anyString(), any(),
                argThat(status -> status.state() == TaskStatus.State.COMPLETED), any());
        verify(materials).releaseExecution(permit);
    }

    @Test void legacyMessageCannotMintAuthorizationOrClearCurrentTask() {
        AnalysisTaskMsg legacy = message(AnalysisTaskMsg.START_ANALYSIS); legacy.setAdmissionId(null);
        consumer.onMessage(legacy);
        verify(failed).record(eq(legacy), eq(0L), any()); verify(mq).convertAndSend("dead-letter", legacy);
        verifyNoInteractions(materials, ai, redisson); verify(redis, never()).delete(anyCollection());
    }
}
