package com.example.server.service;

import com.example.server.dto.AgentFeedback;
import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisResult;
import com.example.server.dto.TaskStage;
import com.example.server.dto.VideoContext;
import com.example.server.repository.AgentCheckpointRepository;
import com.example.server.mapper.AgentCheckpointMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class AgentCheckpointServiceTest {

    private static final String LEGACY_PREFIXED_GOAL_KEY =
            "goal:54b2b5fe74082e71a0452ce641311933add971e73d350987b8a42157b750f876:result";

    @Test
    void oldResultWithModeLikeGoalTextIsReadableOnlyInItsProvenScope() throws Exception {
        ObjectMapper json = new ObjectMapper();
        AgentCheckpointMapper mapper = mock(AgentCheckpointMapper.class);
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        AgentCheckpointRepository repository = new AgentCheckpointRepository(redis, json, mapper, lifecycle);
        AgentCheckpointService service = new AgentCheckpointService(redis, json, repository, lifecycle);
        String originalGoal = "REVIEW\u241Fgoal";
        AgentState original = new AgentState(originalGoal, null,
                new AnalysisResult("原报告", List.of(), List.of(), List.of(), List.of()), null, 1);
        when(lifecycle.isActive(7L)).thenReturn(true);
        when(mapper.findScopedResult(eq(7L), anyString(), eq(LEGACY_PREFIXED_GOAL_KEY), anyString()))
                .thenReturn(List.of(new AgentCheckpointMapper.ResultPayload(
                        LEGACY_PREFIXED_GOAL_KEY, json.writeValueAsString(original))));

        assertNull(service.loadResult(7L, "goal", AnalysisMode.REVIEW));
        assertEquals(original, service.loadResult(7L, originalGoal, AnalysisMode.GENERAL));
        verifyNoInteractions(redis);
    }

    @Test
    void startingNewWorkSuppressesOnlyItsLegacyResultWithoutDeletingTheOriginal() throws Exception {
        ObjectMapper json = new ObjectMapper();
        AgentCheckpointMapper mapper = mock(AgentCheckpointMapper.class);
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        AgentCheckpointRepository repository = new AgentCheckpointRepository(redis, json, mapper, lifecycle);
        AgentCheckpointService service = new AgentCheckpointService(redis, json, repository, lifecycle);
        AgentState legacy = new AgentState("goal", null,
                new AnalysisResult("旧报告", List.of(), List.of(), List.of(), List.of()), null, 1);
        AgentCheckpointMapper.ResultPayload oldRow = new AgentCheckpointMapper.ResultPayload(
                LEGACY_PREFIXED_GOAL_KEY, json.writeValueAsString(legacy));
        String suppressedKey = "legacy-suppressed:v2:REVIEW:0304523efff53f243d76dc81b7c271f922292543cead846ee714f066c3331e5f";
        when(lifecycle.isActive(7L)).thenReturn(true);
        when(mapper.findScopedResult(eq(7L), anyString(), eq(LEGACY_PREFIXED_GOAL_KEY), eq(suppressedKey)))
                .thenReturn(List.of(oldRow), List.of(oldRow, new AgentCheckpointMapper.ResultPayload(suppressedKey, null)));

        assertEquals(legacy, service.loadResult(7L, "goal", AnalysisMode.REVIEW));
        service.suppressLegacyResult(7L, "goal", AnalysisMode.REVIEW);
        assertNull(service.loadResult(7L, "goal", AnalysisMode.REVIEW));
        verify(mapper).upsert(7L, suppressedKey, "LEGACY_RESULT_SUPPRESSED", null);
        verify(mapper, never()).delete(anyLong(), anyString());
        verifyNoInteractions(redis);
    }

    @Test
    void sharedContextProjectionPreservesFixedBindingWithoutTheExecutionGoal() {
        AgentCheckpointRepository repository = mock(AgentCheckpointRepository.class);
        AgentCheckpointService service = new AgentCheckpointService(mock(StringRedisTemplate.class),
                new ObjectMapper(), repository, mock(MediaLifecycleService.class));
        VideoContext.MaterialBinding binding = new VideoContext.MaterialBinding("a".repeat(64),
                "media:fixed-materials", "SUBTITLE", "CUE");
        VideoContext original = new VideoContext("media:7", "current goal", List.of(), binding);
        service.saveContext(7L, original);
        ArgumentCaptor<Object> saved = ArgumentCaptor.forClass(Object.class);
        verify(repository).write(eq(7L), anyString(), anyString(), anyString(), eq("context"),
                eq(TaskStage.CONTEXT_COMPLETED), saved.capture());
        VideoContext projection = (VideoContext) saved.getValue();
        assertEquals("", projection.userGoal());
        assertEquals(binding, projection.binding());
        assertEquals("current goal", original.userGoal());
    }

    @Test
    void persistsRevisionBeforeReplacingGoalCheckpoints() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        AgentCheckpointRepository repository = mock(AgentCheckpointRepository.class);
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        doAnswer(call -> { ((Runnable) call.getArgument(1)).run(); return null; })
                .when(lifecycle).writeRuntimeProjection(anyLong(), any());
        AgentCheckpointService service =
                new AgentCheckpointService(redis, new ObjectMapper(), repository, lifecycle);
        AgentState.AgentPlan plan = new AgentState.AgentPlan("重新审查", List.of("核验第一条结论"));

        service.stageRevision(7L, "审查视频", AnalysisMode.REVIEW, plan);

        ArgumentCaptor<Object> revision = ArgumentCaptor.forClass(Object.class);
        verify(repository).writeStandalone(
                eq(7L), anyString(), anyString(), eq("revision"),
                eq(TaskStage.REVISION_PENDING), revision.capture());
        when(repository.readLocked(anyLong(), anyString(), any(Class.class)))
                .thenReturn(revision.getValue());

        clearInvocations(redis);
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertTrue(service.beginStagedRevision(7L, "审查视频", AnalysisMode.REVIEW));
            verifyNoInteractions(redis);
            var ordered = inOrder(repository);
            ordered.verify(repository).readLocked(eq(7L), anyString(), any(Class.class));
            ordered.verify(repository).deleteByPrefix(eq(7L), anyString());
            TransactionSynchronizationManager.getSynchronizations().forEach(sync -> sync.afterCommit());
            verify(redis).delete(anyString());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test
    void feedbackUsesServerWriteTimeAndExpiresPerRecord() throws Exception {
        ObjectMapper json = new ObjectMapper().findAndRegisterModules();
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        RedisSortedSetFake backing = new RedisSortedSetFake();
        when(redis.opsForZSet()).thenReturn(backing.operations);
        var listOps = mock(org.springframework.data.redis.core.ListOperations.class);
        when(redis.opsForList()).thenReturn(listOps);
        when(listOps.range(anyString(), anyLong(), anyLong())).thenReturn(List.of());
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        when(lifecycle.tryWriteRuntimeProjection(anyLong(), any())).thenAnswer(call -> {
            ((Runnable) call.getArgument(1)).run();
            return true;
        });
        MutableTestClock clock = new MutableTestClock(java.time.Instant.parse("2026-11-24T00:00:00Z"));
        AgentCheckpointService service = new AgentCheckpointService(redis, json,
                mock(AgentCheckpointRepository.class), lifecycle, null, clock);

        service.saveFeedback(new AgentFeedback(7L, "goal", "GENERAL", 1, null, null, null,
                List.of(), null, null, java.time.Instant.parse("2020-01-01T00:00:00Z")));

        AgentFeedback stored = json.readValue(
                backing.entries("agent:feedback:v2:7").get(0).member(), AgentFeedback.class);
        assertEquals(clock.instant(), stored.createdAt());
        assertEquals(1, service.loadFeedback(7L).size());
        clock.advance(java.time.Duration.ofDays(31));
        assertTrue(service.loadFeedback(7L).isEmpty());
    }

    @Test
    void feedbackInsideTheAdmissionTransactionIsProjectedAfterCommit() {
        ObjectMapper json = new ObjectMapper().findAndRegisterModules();
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        RedisSortedSetFake backing = new RedisSortedSetFake();
        when(redis.opsForZSet()).thenReturn(backing.operations);
        var listOps = mock(org.springframework.data.redis.core.ListOperations.class);
        when(redis.opsForList()).thenReturn(listOps);
        when(listOps.range(anyString(), anyLong(), anyLong())).thenReturn(List.of());
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        when(lifecycle.tryWriteRuntimeProjection(anyLong(), any())).thenAnswer(call -> {
            ((Runnable) call.getArgument(1)).run();
            return true;
        });
        AgentCheckpointService service = new AgentCheckpointService(redis, json,
                mock(AgentCheckpointRepository.class), lifecycle, null,
                new MutableTestClock(java.time.Instant.parse("2026-11-24T00:00:00Z")));

        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            service.saveFeedback(new AgentFeedback(7L, "goal", "GENERAL", 1, null, null, null,
                    List.of(), null, null, null));
            verify(lifecycle, never()).tryWriteRuntimeProjection(anyLong(), any());
            TransactionSynchronizationManager.getSynchronizations().forEach(sync -> sync.afterCommit());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }

        verify(lifecycle).tryWriteRuntimeProjection(eq(7L), any());
        assertEquals(1, backing.entries("agent:feedback:v2:7").size());
    }

    @Test
    void legacyAndCurrentFeedbackShareThePerMediaLimit() throws Exception {
        ObjectMapper json = new ObjectMapper().findAndRegisterModules();
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        RedisSortedSetFake backing = new RedisSortedSetFake();
        when(redis.opsForZSet()).thenReturn(backing.operations);
        MutableTestClock clock = new MutableTestClock(java.time.Instant.parse("2026-11-24T00:00:00Z"));
        List<String> legacy = new java.util.ArrayList<>();
        for (int index = 0; index < 250; index++) {
            legacy.add(json.writeValueAsString(new AgentFeedback(7L, "goal", "GENERAL", 1,
                    null, "legacy-" + index, null, List.of(), null, null,
                    clock.instant().minus(java.time.Duration.ofMinutes(index)))));
        }
        legacy.add(json.writeValueAsString(new AgentFeedback(7L, "goal", "GENERAL", 1,
                null, "expired", null, List.of(), null, null,
                clock.instant().minus(java.time.Duration.ofDays(40)))));
        legacy.add(json.writeValueAsString(new AgentFeedback(7L, "goal", "GENERAL", 1,
                null, "no-time", null, List.of(), null, null, null)));
        var listOps = mock(org.springframework.data.redis.core.ListOperations.class);
        when(redis.opsForList()).thenReturn(listOps);
        when(listOps.range("agent:feedback:7", 0, -1)).thenReturn(legacy);
        when(redis.opsForZSet()).thenReturn(backing.operations);
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        when(lifecycle.tryWriteRuntimeProjection(anyLong(), any())).thenAnswer(call -> {
            ((Runnable) call.getArgument(1)).run();
            return true;
        });
        AgentCheckpointService service = new AgentCheckpointService(redis, json,
                mock(AgentCheckpointRepository.class), lifecycle, null, clock);
        service.saveFeedback(new AgentFeedback(7L, "goal", "GENERAL", -1, null, "current",
                null, List.of(), null, null, null));

        List<AgentFeedback> merged = service.loadFeedback(7L);

        assertEquals(200, merged.size());
        assertEquals("current", merged.get(199).comment());
        assertFalse(merged.stream().anyMatch(item -> "expired".equals(item.comment())));
        assertFalse(merged.stream().anyMatch(item -> "no-time".equals(item.comment())));
        assertEquals("legacy-0", merged.get(198).comment());
    }

    @Test
    void unconfirmedFeedbackWriteIsNotReportedAsSuccess() throws Exception {
        ObjectMapper json = new ObjectMapper().findAndRegisterModules();
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        RedisSortedSetFake backing = new RedisSortedSetFake();
        when(redis.opsForZSet()).thenReturn(backing.operations);
        var listOps = mock(org.springframework.data.redis.core.ListOperations.class);
        when(redis.opsForList()).thenReturn(listOps);
        when(listOps.range(anyString(), anyLong(), anyLong())).thenReturn(List.of());
        doThrow(new IllegalStateException("redis unavailable"))
                .when(backing.operations).add(anyString(), anyString(), anyDouble());
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        when(lifecycle.tryWriteRuntimeProjection(anyLong(), any())).thenAnswer(call -> {
            ((Runnable) call.getArgument(1)).run();
            return true;
        });
        AgentCheckpointService service = new AgentCheckpointService(redis, json,
                mock(AgentCheckpointRepository.class), lifecycle);

        var error = assertThrows(com.example.server.exception.BusinessException.class,
                () -> service.saveFeedback(new AgentFeedback(7L, "goal", "GENERAL", 1,
                        null, null, null, List.of(), null, null, null)));
        assertEquals(com.example.server.common.ErrorCode.SERVICE_UNAVAILABLE, error.errorCode());
        assertEquals("FEEDBACK_UNSAVED", error.reason());
    }

    @Test
    void revisionInputIsBoundToTheAdmissionThatStagedIt() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        AgentCheckpointRepository repository = mock(AgentCheckpointRepository.class);
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        doAnswer(call -> { ((Runnable) call.getArgument(1)).run(); return null; })
                .when(lifecycle).writeRuntimeProjection(anyLong(), any());
        AgentCheckpointService service =
                new AgentCheckpointService(redis, new ObjectMapper(), repository, lifecycle);
        AgentState.AgentPlan plan = new AgentState.AgentPlan("重新审查", List.of("核验第一条结论"));

        service.stageRevision(7L, "审查视频", AnalysisMode.REVIEW, plan, "admission-1",
                "原目标", AnalysisMode.LEARNING);

        ArgumentCaptor<Object> staged = ArgumentCaptor.forClass(Object.class);
        verify(repository).writeStandalone(eq(7L), anyString(), anyString(), eq("revision"),
                eq(TaskStage.REVISION_PENDING), staged.capture());
        when(repository.readLocked(anyLong(), anyString(), any(Class.class)))
                .thenReturn(staged.getValue());

        assertFalse(service.beginStagedRevision(7L, "审查视频", AnalysisMode.REVIEW,
                "admission-2", null));
        verify(repository, never()).deleteByPrefix(anyLong(), anyString());

        assertTrue(service.beginStagedRevision(7L, "审查视频", AnalysisMode.REVIEW,
                "admission-2", "admission-1"));
        verify(repository).deleteByPrefix(eq(7L), anyString());
        ArgumentCaptor<Object> applied = ArgumentCaptor.forClass(Object.class);
        verify(repository).writeStandalone(eq(7L), anyString(), anyString(), eq("revision"),
                eq(TaskStage.REVISION_APPLIED), applied.capture());
        String serialized = new ObjectMapper().writeValueAsString(applied.getValue());
        assertTrue(serialized.contains("admission-1"));
        assertTrue(serialized.contains("原目标"));
    }
}
