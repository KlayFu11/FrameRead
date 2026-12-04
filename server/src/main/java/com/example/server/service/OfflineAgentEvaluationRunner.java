package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.dto.VideoContext;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Value;

import java.io.InputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Component
@ConditionalOnProperty(name = "agent.evaluation.enabled", havingValue = "true")
public class OfflineAgentEvaluationRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(OfflineAgentEvaluationRunner.class);

    private final AgentLoopService agentLoopService;
    private final AgentEvaluationService evaluationService;
    private final AgentTelemetry telemetry;
    private final ObjectMapper objectMapper;
    private final EvidenceVerificationService evidenceVerification;
    private final String outputDirectory;

    public OfflineAgentEvaluationRunner(AgentLoopService agentLoopService,
                                        AgentEvaluationService evaluationService,
                                        AgentTelemetry telemetry,
                                        ObjectMapper objectMapper,
                                        EvidenceVerificationService evidenceVerification,
                                        @Value("${agent.evaluation.output-directory:}") String outputDirectory) {
        this.agentLoopService = agentLoopService;
        this.evaluationService = evaluationService;
        this.telemetry = telemetry;
        this.objectMapper = objectMapper;
        this.evidenceVerification = evidenceVerification;
        this.outputDirectory = outputDirectory;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        List<GoldenTask> tasks;
        try (InputStream input = new ClassPathResource(
                "evaluation/golden-video-tasks.json").getInputStream()) {
            tasks = objectMapper.readValue(input, new TypeReference<List<GoldenTask>>() { });
        }

        // 只有运维显式配置本地目录时保存评估产物，不进入正常分析日志。
        Path directory = outputDirectory.isBlank() ? null : Path.of(outputDirectory);
        if (directory != null) {
            Files.createDirectories(directory);
            for (int index = 0; index < tasks.size(); index++) {
                if (Files.exists(directory.resolve(String.format(Locale.ROOT, "%02d.json", index + 1)))) {
                    throw new IllegalStateException("评估输出目录包含同名结果，请使用新的运行目录");
                }
            }
        }
        int passed = 0;
        for (int index = 0; index < tasks.size(); index++) {
            GoldenTask task = tasks.get(index);
            String traceId = telemetry.start(-1L - index, task.context().userGoal());
            telemetry.bind(traceId);
            try {
                AgentState state = agentLoopService.run(task.context());
                Map<String, Object> metrics = evaluationService.evaluate(task.context(), state);
                double keywordCoverage = keywordCoverage(
                        state.result().toMarkdown(), task.expectedKeywords());
                boolean success = Boolean.TRUE.equals(metrics.get("structuredValid"))
                        && ((Number) metrics.get("claimEvidenceSupportRate")).doubleValue() >= 0.8
                        && keywordCoverage >= 0.8;
                if (success) passed++;
                if (directory != null) writeDiagnostic(directory, index, task, state, metrics, keywordCoverage, success, null);
                log.info("offline_agent_evaluation name={} success={} keywordCoverage={} metrics={}",
                        task.name(), success, keywordCoverage, metrics);
            } catch (RuntimeException e) {
                if (directory != null) writeDiagnostic(directory, index, task, null, Map.of(), 0, false, e.getClass().getName());
                log.warn("offline_agent_evaluation_failed name={} traceId={} failureClass={}",
                        task.name(), traceId, e.getClass().getName());
            } finally {
                telemetry.flush(traceId);
                telemetry.clear();
            }
        }
        log.info("offline_agent_evaluation_completed passed={} total={}", passed, tasks.size());
    }

    private void writeDiagnostic(Path directory, int index, GoldenTask task, AgentState state,
                                 Map<String, Object> metrics, double keywordCoverage,
                                 boolean success, String failureClass) throws IOException {
        Map<String, Object> artifact = new LinkedHashMap<>();
        artifact.put("name", task.name());
        artifact.put("context", task.context());
        artifact.put("state", state);
        artifact.put("metrics", metrics);
        artifact.put("keywordCoverage", keywordCoverage);
        artifact.put("success", success);
        artifact.put("failureClass", failureClass);
        if (state != null && state.result() != null) {
            artifact.put("evidenceChecks", state.result().evidence().stream().map(evidence -> Map.of(
                    "evidence", evidence,
                    "timestampCovered", evidenceVerification.timestampCovered(task.context(), evidence),
                    "supported", evidenceVerification.supported(task.context(), evidence))).toList());
            artifact.put("claimChecks", state.result().conclusions().stream().map(claim -> Map.of(
                    "claim", claim, "supported", state.result().evidence().stream().anyMatch(
                            evidence -> evidenceVerification.supportsClaim(task.context(), claim, evidence)))).toList());
        }
        Files.writeString(directory.resolve(String.format(Locale.ROOT, "%02d.json", index + 1)),
                objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(artifact), StandardOpenOption.CREATE_NEW);
    }

    private double keywordCoverage(String output, List<String> expectedKeywords) {
        if (expectedKeywords.isEmpty()) return 1;
        String normalized = output.toLowerCase(Locale.ROOT);
        long hits = expectedKeywords.stream()
                .map(keyword -> keyword.toLowerCase(Locale.ROOT))
                .filter(normalized::contains)
                .count();
        return (double) hits / expectedKeywords.size();
    }

    public record GoldenTask(
            String name,
            VideoContext context,
            List<String> expectedKeywords
    ) {
        public GoldenTask {
            if (name == null || name.isBlank()) throw new IllegalArgumentException("task name is required");
            if (context == null) throw new IllegalArgumentException("task context is required");
            expectedKeywords = expectedKeywords == null ? List.of() : List.copyOf(expectedKeywords);
        }
    }
}
