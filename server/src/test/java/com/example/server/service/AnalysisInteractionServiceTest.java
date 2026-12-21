package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisResult;
import com.example.server.dto.ConversationTurn;
import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoEvidenceHit;
import com.example.server.exception.BusinessException;
import com.example.server.entity.MediaFile;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AnalysisInteractionServiceTest {

    private final AiService ai = mock(AiService.class);
    private final AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
    private final ConversationStore conversations = mock(ConversationStore.class);
    private final AgentLoopService agentLoop = mock(AgentLoopService.class);
    private final LongVideoContextService retrieval = mock(LongVideoContextService.class);
    private final AnalysisDispatchService dispatch = mock(AnalysisDispatchService.class);
    private final AgentTelemetry telemetry = mock(AgentTelemetry.class);
    private final MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
    private final AgentState report = new AgentState("goal", null,
            new AnalysisResult("report", List.of("done"), List.of(), List.of(), List.of()), null, 1);
    private final AnalysisInteractionService service = new AnalysisInteractionService(ai, checkpoints,
            conversations, agentLoop, retrieval, dispatch, telemetry, lifecycle);

    AnalysisInteractionServiceTest() {
        VideoContext context = new VideoContext("video", "goal", List.of());
        when(ai.requireInteractiveMaterialContext(7L)).thenReturn(context);
        when(checkpoints.loadReportView(7L, "goal", AnalysisMode.GENERAL))
                .thenReturn(new AgentCheckpointService.ReportView(report, "report-1"));
        when(lifecycle.requireActive(7L)).thenReturn(new MediaFile());
        when(telemetry.start(anyLong(), anyString(), any())).thenReturn("trace");
        when(agentLoop.executeWithinBudget(any())).thenAnswer(call ->
                ((Supplier<?>) call.getArgument(0)).get());
        when(agentLoop.answerFollowUp(any(), any(), any(), any(), any())).thenReturn("回答");
        when(retrieval.searchEvidence(eq(7L), any())).thenReturn(List.of(
                new VideoEvidenceHit(1000, 2000, "PLATFORM_SUBTITLE", "证据", "语音", List.of())));
        when(lifecycle.tryWriteRuntimeProjection(eq(7L), any())).thenAnswer(call -> {
            ((Runnable) call.getArgument(1)).run();
            return true;
        });
    }

    @Test
    void changedReportIdentityIsRejectedBeforeAnyModelCall() {
        when(checkpoints.loadReportView(7L, "goal", AnalysisMode.GENERAL))
                .thenReturn(new AgentCheckpointService.ReportView(report, "report-2"));

        BusinessException error = assertThrows(BusinessException.class,
                () -> service.followUp(3L, 7L, "goal", AnalysisMode.GENERAL, "question", "report-1"));

        assertEquals("REPORT_CHANGED", error.reason());
        verifyNoInteractions(conversations);
        verify(agentLoop, never()).answerFollowUp(any(), any(), any(), any(), any());
        verify(dispatch, never()).requireAiQuota(anyLong());
    }

    @Test
    void historyFailureStopsBeforeTheModelCall() {
        when(conversations.load(eq(7L), anyString(), eq("report-1")))
                .thenThrow(new ConversationUnavailableException("read failed", null));

        BusinessException error = assertThrows(BusinessException.class,
                () -> service.followUp(3L, 7L, "goal", AnalysisMode.GENERAL, "question", "report-1"));

        assertEquals("FOLLOW_UP_HISTORY_UNAVAILABLE", error.reason());
        verify(agentLoop, never()).answerFollowUp(any(), any(), any(), any(), any());
        verify(dispatch, never()).requireAiQuota(anyLong());
    }

    @Test
    void missingMaterialsAreRejectedBeforeHistoryIsRead() {
        when(ai.requireInteractiveMaterialContext(7L)).thenThrow(new VideoContextNotReadyException());

        assertThrows(VideoContextNotReadyException.class,
                () -> service.followUp(3L, 7L, "goal", AnalysisMode.GENERAL, "question", null));
        verifyNoInteractions(conversations);
    }

    @Test
    void answerIsSavedUnderTheReportCapturedAtRequestStart() {
        ConversationTurn previous = new ConversationTurn("old q", "old a", "report-1", 1L);
        when(conversations.load(eq(7L), anyString(), eq("report-1"))).thenReturn(List.of(previous));

        AnalysisInteractionService.FollowUpResult result = service.followUp(
                3L, 7L, "goal", AnalysisMode.GENERAL, "question", "report-1");

        assertEquals("回答", result.answer());
        assertNull(result.reason());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<VideoEvidenceHit>> evidence = ArgumentCaptor.forClass(List.class);
        verify(agentLoop).answerFollowUp(any(), anyString(), eq(List.of(previous)), evidence.capture(), eq("question"));
        assertEquals(1, evidence.getValue().size());
        verify(conversations).append(eq(7L), anyString(), eq("report-1"), eq("question"), eq("回答"));
        verify(dispatch).requireAiQuota(3L);
    }

    @Test
    void answerSurvivesWhenConversationWriteIsUnconfirmed() {
        when(lifecycle.tryWriteRuntimeProjection(eq(7L), any())).thenReturn(false);

        AnalysisInteractionService.FollowUpResult result = service.followUp(
                3L, 7L, "goal", AnalysisMode.GENERAL, "question", "report-1");

        assertEquals("回答", result.answer());
        assertEquals("FOLLOW_UP_HISTORY_UNSAVED", result.reason());
    }

    @Test
    void legacyScopeWithoutReportUsesTheMediaConversationGroup() {
        service.followUp(3L, 7L, null, AnalysisMode.GENERAL, "question", null);

        verify(checkpoints, never()).loadReportView(anyLong(), anyString(), any());
        verify(conversations).load(eq(7L), eq("media"), eq("LEGACY"));
        verify(conversations).append(eq(7L), eq("media"), eq("LEGACY"), eq("question"), eq("回答"));
    }
}
