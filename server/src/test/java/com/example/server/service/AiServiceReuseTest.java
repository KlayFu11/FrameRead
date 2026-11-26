package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisResult;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.dto.FixedMediaMaterials;
import com.example.server.dto.VideoContext;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.service.mode.ModeRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiServiceReuseTest {
    final MediaFileMapper mapper = mock(MediaFileMapper.class);
    final VideoContextService builder = mock(VideoContextService.class);
    final AgentLoopService agent = mock(AgentLoopService.class);
    final AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
    final MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
    final FixedMaterialStore materials = mock(FixedMaterialStore.class);
    final RetrievalSnapshotService retrieval = mock(RetrievalSnapshotService.class);
    final AnalysisWorkService work = mock(AnalysisWorkService.class);
    final SummaryProjectionService summaries = mock(SummaryProjectionService.class);
    final ReportReuseService reportReuse = mock(ReportReuseService.class);
    final ReuseCandidateService candidates = mock(ReuseCandidateService.class);
    final ModeRegistry modes = mock(ModeRegistry.class);
    final MediaFile media = new MediaFile();
    final FixedMaterialStore.Execution execution =
            new FixedMaterialStore.Execution(7L, "scope", "admission", "execution", Long.MAX_VALUE);

    AiServiceReuseTest() {
        media.setId(7L); media.setUserId(3L); media.setFilePath("source"); media.setSourceType("LOCAL");
        media.setSourceSha256("a".repeat(64)); media.setFixedMaterialsFingerprint("f".repeat(64));
        when(lifecycle.requireActive(7L)).thenReturn(media);
        when(lifecycle.withActiveMedia(eq(7L), any())).thenAnswer(call -> ((Supplier<?>) call.getArgument(1)).get());
        when(modes.rulesVersion()).thenReturn("rules");
        when(retrieval.executionBudget(execution)).thenReturn(mock(AgentExecutionBudget.Scope.class));
        when(summaries.recordPending(execution)).thenReturn(1L);
    }

    FixedMediaMaterials fixed() {
        var processing = new FixedMediaMaterials.TextProcessing("ALIYUN", "paraformer", "cfg",
                "asr-segment-60s-v1", "COMPLETE");
        var text = new FixedMediaMaterials.TextMaterial("ASR", null, null, "FRAGMENT", null, null,
                List.of(new FixedMediaMaterials.TextObservation(0, 1000, "raw", "raw", "FRAGMENT", "VALID")),
                List.of(), processing);
        var context = FixedMaterialContext.compose("source", text, List.of())
                .bind(new VideoContext.MaterialBinding("f".repeat(64), "media:fixed-materials", "ASR", "FRAGMENT"));
        return new FixedMediaMaterials("s4-v2", "f".repeat(64), "text-v1", "context-v1", text, List.of(),
                context, new FixedMediaMaterials.InputIdentity("a".repeat(64), "LOCAL", null, null, null));
    }

    AiService service() {
        AiService service = new AiService(mapper, builder, mock(LongVideoContextService.class), agent,
                checkpoints, mock(AgentTelemetry.class), mock(MediaService.class), mock(TaskEventService.class),
                modes, lifecycle, materials, retrieval, work, summaries);
        service.setReuseServices(reportReuse, candidates);
        return service;
    }

    @Test
    void reportHitCommitsTheTargetReportWithoutRetrievalOrAgentCalls() {
        var fixed = fixed();
        when(materials.read(7L)).thenReturn(fixed);
        var current = new AnalysisWorkService.Work();
        current.action = AnalysisTaskMsg.START_ANALYSIS;
        current.stage = com.example.server.dto.TaskStage.CONSUMING;
        when(work.current(7L, "goal", AnalysisMode.GENERAL)).thenReturn(current);
        when(work.route(execution)).thenReturn(null);
        AgentState source = new AgentState("goal", null,
                new AnalysisResult("reused title", List.of("reused conclusion"), List.of(), List.of(), List.of()), null, 1);
        when(reportReuse.find(eq(media), eq("goal"), eq(AnalysisMode.GENERAL), anyString(), eq("rules")))
                .thenReturn(new ReportReuseService.ReusedReport(source, 9L));
        doAnswer(call -> {
            ((java.util.function.LongSupplier) call.getArgument(3)).getAsLong();
            return null;
        }).when(work).completeWithSummary(eq(execution), eq("rules"), anyString(), any());

        service().asyncAnalyze(7L, "goal", AnalysisMode.GENERAL, execution);

        verify(reportReuse).find(eq(media), eq("goal"), eq(AnalysisMode.GENERAL), anyString(), eq("rules"));
        verify(work).markRoute(execution, "REPORT_REUSE");
        verify(work).completeWithSummary(eq(execution), eq("rules"), anyString(), any());
        verify(checkpoints).saveResult(eq(execution), any(AgentState.class), eq(AnalysisMode.GENERAL));
        verify(candidates).registerReport(3L, "goal", AnalysisMode.GENERAL, 7L);
        verifyNoInteractions(agent);
        verify(retrieval, never()).prepare(anyLong(), any(VideoContext.class), any());
    }

    @Test
    void persistedLocalRouteSkipsCandidateLookupAndStillRunsLocalAnalysis() {
        var fixed = fixed();
        when(materials.read(7L)).thenReturn(fixed);
        var current = new AnalysisWorkService.Work();
        current.action = AnalysisTaskMsg.START_ANALYSIS;
        when(work.current(7L, "goal", AnalysisMode.GENERAL)).thenReturn(current);
        when(work.route(execution)).thenReturn("LOCAL");
        AgentState result = new AgentState("goal", null,
                new AnalysisResult("local title", List.of(), List.of(), List.of(), List.of()), null, 1);
        when(agent.run(eq(7L), any(VideoContext.class), any(), eq(execution))).thenReturn(result);
        doAnswer(call -> {
            ((java.util.function.LongSupplier) call.getArgument(3)).getAsLong();
            return null;
        }).when(work).completeWithSummary(eq(execution), eq("rules"), anyString(), any());

        service().asyncAnalyze(7L, "goal", AnalysisMode.GENERAL, execution);

        verifyNoInteractions(reportReuse);
        verify(retrieval).prepare(eq(7L), any(VideoContext.class), eq(execution));
        verify(agent).run(eq(7L), any(VideoContext.class), any(), eq(execution));
    }

    @Test
    void disappearedReportCandidateDowngradesThePersistedRouteBeforeLocalAnalysis() {
        var fixed = fixed();
        when(materials.read(7L)).thenReturn(fixed);
        var current = new AnalysisWorkService.Work();
        current.action = AnalysisTaskMsg.START_ANALYSIS;
        when(work.current(7L, "goal", AnalysisMode.GENERAL)).thenReturn(current);
        when(work.route(execution)).thenReturn(AnalysisWorkService.ROUTE_REPORT_REUSE);
        when(reportReuse.find(eq(media), eq("goal"), eq(AnalysisMode.GENERAL), anyString(), eq("rules")))
                .thenReturn(null);
        AgentState result = new AgentState("goal", null,
                new AnalysisResult("local fallback", List.of(), List.of(), List.of(), List.of()), null, 1);
        when(agent.run(eq(7L), any(VideoContext.class), any(), eq(execution))).thenReturn(result);
        doAnswer(call -> {
            ((java.util.function.LongSupplier) call.getArgument(3)).getAsLong();
            return null;
        }).when(work).completeWithSummary(eq(execution), eq("rules"), anyString(), any());

        service().asyncAnalyze(7L, "goal", AnalysisMode.GENERAL, execution);

        verify(work).markRoute(execution, AnalysisWorkService.ROUTE_LOCAL);
        verify(retrieval).prepare(eq(7L), any(VideoContext.class), eq(execution));
        verify(agent).run(eq(7L), any(VideoContext.class), any(), eq(execution));
    }
}
