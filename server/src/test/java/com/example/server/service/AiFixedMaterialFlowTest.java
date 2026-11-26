package com.example.server.service;

import com.example.server.dto.*;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.service.mode.ModeRegistry;
import com.example.server.utils.DeepSeekUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import java.util.List;
import java.util.function.Supplier;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiFixedMaterialFlowTest {
    final FixedMaterialStore materials = mock(FixedMaterialStore.class);
    final VideoContextService builder = mock(VideoContextService.class);
    final AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
    final AgentLoopService agent = mock(AgentLoopService.class);
    final MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
    final MediaFile media = new MediaFile();
    final VideoContext context = new VideoContext("video", "", List.of(
            new VideoContext.VideoSegment(1200, 4700, "original adopted text", List.of(), List.of())));
    final FixedMediaMaterials fixed = new FixedMediaMaterials("s4-v1", "f".repeat(64), "text-v1", "context-v1", null, List.of(), context);
    final FixedMaterialStore.Execution permit = new FixedMaterialStore.Execution(7L, "scope", "admission", "exec", Long.MAX_VALUE);
    final FixedMaterialStore.BuildClaim claim = new FixedMaterialStore.BuildClaim(7L, "attempt", permit);
    final AgentState result = new AgentState("goal", null,
            new AnalysisResult("summary", List.of(), List.of(), List.of(), List.of()), null, 1);

    AiFixedMaterialFlowTest() {
        media.setId(7L); media.setFilePath("video");
        when(lifecycle.requireActive(7L)).thenReturn(media);
        when(lifecycle.withActiveMedia(eq(7L), any())).thenAnswer(c -> ((Supplier<?>)c.getArgument(1)).get());
        when(agent.run(eq(7L), any(), any())).thenReturn(result);
    }

    final RetrievalSnapshotService retrieval = mock(RetrievalSnapshotService.class);

    AiService service() {
        return new AiService(mock(MediaFileMapper.class), builder, mock(LongVideoContextService.class), agent,
                checkpoints, mock(AgentTelemetry.class), mock(MediaService.class), mock(TaskEventService.class),
                mock(ModeRegistry.class), lifecycle, materials, retrieval);
    }

    @Test void oldReportWithoutRecoverableMaterialsRejectsDependentWorkWithReimportHint() {
        media.setAiSummary("saved historical report");
        var failure = assertThrows(com.example.server.exception.BusinessException.class,
                () -> service().requireMaterialContext(7L));
        assertEquals(com.example.server.common.ErrorCode.CONFLICT, failure.errorCode());
        assertEquals("SOURCE_CONTEXT_UNAVAILABLE", failure.reason());
        assertTrue(failure.getMessage().contains("重新导入"));
        verifyNoInteractions(builder, agent, retrieval);
        assertEquals("saved historical report", media.getAiSummary());
    }

    @Test void mediaWithoutReportOrMaterialsReportsContextNotReady() {
        assertThrows(VideoContextNotReadyException.class, () -> service().requireMaterialContext(7L));
        verifyNoInteractions(builder, agent, retrieval);
    }

    @Test void dependencyFailureIsReportedAsTemporarilyUnavailableInsteadOfMissingMaterials() {
        when(materials.read(7L)).thenThrow(new IllegalStateException("database unavailable"));

        var failure = assertThrows(com.example.server.exception.BusinessException.class,
                () -> service().requireMaterialContext(7L));

        assertEquals(com.example.server.common.ErrorCode.SERVICE_UNAVAILABLE, failure.errorCode());
        assertEquals("MATERIAL_CHECK_UNAVAILABLE", failure.reason());
        verify(builder, never()).prepare(any(), any(), any(), any(), any());
    }

    @Test void wrappedStorageFailureIsTemporarilyUnavailableInsteadOfMissingMaterials() {
        var unavailable = new com.example.server.exception.BusinessException(
                com.example.server.common.ErrorCode.CONFLICT, "SOURCE_MATERIALS_UNAVAILABLE");
        unavailable.initCause(new IllegalStateException("MATERIAL_SNAPSHOT_READ_FAILED",
                new IllegalStateException("object store unreachable")));
        when(materials.read(7L)).thenThrow(unavailable);

        var failure = assertThrows(com.example.server.exception.BusinessException.class,
                () -> service().requireMaterialContext(7L));

        assertEquals(com.example.server.common.ErrorCode.SERVICE_UNAVAILABLE, failure.errorCode());
        assertEquals("MATERIAL_CHECK_UNAVAILABLE", failure.reason());
    }

    @Test void confirmedMissingMaterialsStillKeepTheSavedReportReadable() {
        when(materials.read(7L)).thenThrow(new com.example.server.exception.BusinessException(
                com.example.server.common.ErrorCode.CONFLICT, "SOURCE_MATERIALS_UNAVAILABLE"));
        media.setAiSummary("saved historical report");

        var failure = assertThrows(com.example.server.exception.BusinessException.class,
                () -> service().requireMaterialContext(7L));

        assertEquals(com.example.server.common.ErrorCode.CONFLICT, failure.errorCode());
        assertEquals("SOURCE_CONTEXT_UNAVAILABLE", failure.reason());
        assertEquals("saved historical report", media.getAiSummary());
    }

    @Test void publishedMaterialsOverrideOlderCachedContextWithoutReprocessing() {
        when(materials.read(7L)).thenReturn(fixed);
        service().asyncAnalyze(7L, "new goal", AnalysisMode.REVIEW, permit);
        verify(agent).run(eq(7L), argThat(c -> c.userGoal().equals("new goal") && c.segments().equals(context.segments())
                && c.binding() != null && c.binding().fingerprint().equals("f".repeat(64))
                && c.binding().checkpointKey().equals("media:fixed-materials")), any());
        verifyNoInteractions(builder); verify(checkpoints, never()).loadContext(anyLong());
        var order = inOrder(retrieval, agent);
        order.verify(retrieval).executionBudget(permit);
        order.verify(retrieval).prepare(eq(7L), any(VideoContext.class), eq(permit));
        order.verify(agent).run(eq(7L), any(VideoContext.class), any());
    }

    @Test void interactiveMaterialReadIncludesTheSamePublishedBinding() {
        when(materials.read(7L)).thenReturn(fixed);
        VideoContext restored = service().requireMaterialContext(7L);
        assertEquals("f".repeat(64), restored.binding().fingerprint());
        assertEquals(context.segments(), restored.segments());
    }

    @Test void firstConstructionPublishesBeforeAgentConsumesGoalView() {
        when(materials.claimBuild(permit)).thenReturn(claim);
        when(builder.prepare(eq(7L), eq("video"), isNull(), eq("attempt"), any(Runnable.class), eq(claim))).thenReturn(fixed);
        when(materials.publish(claim, fixed)).thenReturn(fixed);
        service().asyncAnalyze(7L, "goal", AnalysisMode.GENERAL, permit);
        var order = inOrder(materials, builder, checkpoints, agent);
        order.verify(materials).claimBuild(permit);
        order.verify(builder).prepare(eq(7L), eq("video"), isNull(), eq("attempt"), any(Runnable.class), eq(claim));
        order.verify(materials).publish(claim, fixed);
        order.verify(checkpoints).saveContext(eq(7L), argThat(c -> c.segments().equals(context.segments())
                && c.binding() != null && c.binding().fingerprint().equals(fixed.fingerprint())));
        order.verify(agent).run(eq(7L), argThat(c -> c.userGoal().equals("goal")), any());
    }

    @Test void unknownPublicationNeverDeletesPossiblyAdoptedResources() {
        when(materials.claimBuild(permit)).thenReturn(claim);
        when(builder.prepare(eq(7L), eq("video"), isNull(), eq("attempt"), any(Runnable.class), eq(claim))).thenReturn(fixed);
        when(materials.publish(claim, fixed)).thenThrow(new FixedMaterialStore.MaterialCoordinationException("UNKNOWN_COMMIT"));
        assertThrows(FixedMaterialStore.MaterialCoordinationException.class, () -> service().asyncAnalyze(7L, "goal", AnalysisMode.GENERAL, permit));
        verify(materials, never()).abandon(any()); verify(builder, never()).deleteEvidenceFrames(any()); verifyNoInteractions(agent);
    }

    @Test void directLegacyCallerCannotBuildWithoutAdmittedExecution() {
        assertThrows(IllegalStateException.class, () -> service().asyncAnalyze(7L, "goal"));
        verifyNoInteractions(builder, agent); verify(materials, never()).claimBuild(any());
    }

    @Test void lostAuthorizationIsPropagatedDuringPreparationBeforePublishingOrCallingAgent() {
        when(materials.claimBuild(permit)).thenReturn(claim);
        doNothing().doThrow(new FixedMaterialStore.MaterialCoordinationException("EXECUTION_LOST"))
                .when(materials).renewBuild(claim);
        when(builder.prepare(eq(7L), eq("video"), isNull(), eq("attempt"), any(Runnable.class), eq(claim))).thenAnswer(call -> {
            ((Runnable) call.getArgument(4)).run();
            throw new AssertionError("失权后不应继续准备");
        });
        assertThrows(FixedMaterialStore.MaterialCoordinationException.class,
                () -> service().asyncAnalyze(7L, "goal", AnalysisMode.GENERAL, permit));
        verify(materials).abandon(claim);
        verify(materials, never()).publish(any(), any());
        verifyNoInteractions(agent);
    }
}
