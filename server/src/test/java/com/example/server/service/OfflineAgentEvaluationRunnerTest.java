package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.DefaultApplicationArguments;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(OutputCaptureExtension.class)
class OfflineAgentEvaluationRunnerTest {
    @TempDir Path output;

    @Test
    void explicitDiagnosticDirectoryPreservesActualResultAndFailedEvidenceWithoutChangingScores() throws Exception {
        AgentLoopService loop = mock(AgentLoopService.class);
        AgentEvaluationService evaluation = mock(AgentEvaluationService.class);
        AgentTelemetry telemetry = mock(AgentTelemetry.class);
        ObjectMapper mapper = new ObjectMapper();
        AnalysisResult result = new AnalysisResult("诊断产物", List.of("结论"),
                List.of(new AnalysisResult.Evidence(125_000, "ASR", "原文", "结论")), List.of("建议"), List.of());
        AgentState state = new AgentState("目标", new AgentState.AgentPlan("目标", List.of("任务")), result,
                new AgentState.CriticResult(false, List.of("来源不符"), List.of(), List.of(), List.of()), 2);
        when(loop.run(any(com.example.server.dto.VideoContext.class))).thenReturn(state);
        when(evaluation.evaluate(any(com.example.server.dto.VideoContext.class), any(AgentState.class))).thenReturn(Map.of("structuredValid", true,
                "claimEvidenceSupportRate", 0.0));
        new OfflineAgentEvaluationRunner(loop, evaluation, telemetry, mapper,
                new EvidenceVerificationService(), output.toString()).run(new DefaultApplicationArguments());

        var diagnostic = mapper.readTree(Files.readString(output.resolve("01.json")));
        assertFalse(diagnostic.get("success").asBoolean());
        assertEquals("ASR", diagnostic.at("/state/result/evidence/0/source").asText());
        assertEquals("来源不符", diagnostic.at("/state/critique/feedback/0").asText());
        assertFalse(diagnostic.at("/evidenceChecks/0/supported").asBoolean());
        assertTrue(diagnostic.at("/evidenceChecks/0/timestampCovered").asBoolean());
        try (var files = Files.list(output)) { assertEquals(4, files.count()); }
        clearInvocations(loop);
        assertThrows(IllegalStateException.class, () -> new OfflineAgentEvaluationRunner(loop, evaluation, telemetry,
                mapper, new EvidenceVerificationService(), output.toString()).run(new DefaultApplicationArguments()));
        verifyNoInteractions(loop);
        assertEquals(diagnostic, mapper.readTree(Files.readString(output.resolve("01.json"))));
    }

    @Test
    void runtimeFailureProducesAnInspectableArtifactWithoutCopyingProviderErrorPayload(CapturedOutput captured) throws Exception {
        AgentLoopService loop = mock(AgentLoopService.class);
        when(loop.run(any(com.example.server.dto.VideoContext.class)))
                .thenThrow(new IllegalStateException("synthetic-sensitive-provider-payload"));
        new OfflineAgentEvaluationRunner(loop, mock(AgentEvaluationService.class), mock(AgentTelemetry.class),
                new ObjectMapper(), new EvidenceVerificationService(), output.toString())
                .run(new DefaultApplicationArguments());
        String json = Files.readString(output.resolve("01.json"));
        var diagnostic = new ObjectMapper().readTree(json);
        assertFalse(diagnostic.get("success").asBoolean());
        assertEquals(IllegalStateException.class.getName(), diagnostic.get("failureClass").asText());
        assertTrue(diagnostic.get("state").isNull());
        assertFalse(json.contains("synthetic-sensitive-provider-payload"));
        assertFalse(captured.getAll().contains("synthetic-sensitive-provider-payload"));
        assertTrue(captured.getAll().contains("failureClass=java.lang.IllegalStateException"));
    }
}
