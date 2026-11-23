package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.TaskStage;
import com.example.server.dto.VideoContext;
import com.example.server.repository.AgentCheckpointRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class AgentCheckpointServiceTest {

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
        verify(repository).deleteByPrefix(eq(7L), anyString());
        verify(repository).write(
                eq(7L), anyString(), anyString(), anyString(), eq("plan"),
                eq(TaskStage.PLAN_COMPLETED), eq(plan));
        verify(repository).writeStandalone(
                eq(7L), anyString(), anyString(), eq("revision"),
                eq(TaskStage.REVISION_APPLIED), any());
    }
}
