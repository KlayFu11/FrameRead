package com.example.server.utils;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.example.server.dto.AnalysisResult;
import com.example.server.dto.VideoContext;
import com.example.server.dto.AgentState;
import com.example.server.service.AgentTelemetry;
import com.example.server.service.AgentExecutionBudget;
import com.example.server.service.FixedMaterialStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.support.PropertySourcesPlaceholderConfigurer;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.ResourcePropertySource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelAdaptersTest {

    private final Map<String, HttpServer> servers = new HashMap<>();

    @Test
    void missingChatResponseRecordsUnknownUsageBeforeRejectingFurtherWorkUnderHardBudget() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.initialize();
        try {
            DeepSeekUtils adapter = new DeepSeekUtils("fixture", "http://127.0.0.1", "fixture", 5, 1, 1, 5,
                    mock(AgentTelemetry.class), new ObjectMapper(), executor);
            ReflectionTestUtils.setField(adapter, "chatModel", mock(ChatModel.class));
            var evidence = new VideoContext.VideoSegment(0, 1_000, "fixture", List.of(), List.of());
            try (var budget = AgentExecutionBudget.open(5_000, 1, 1_000, 5, null)) {
                assertThrows(AgentExecutionBudget.BudgetExceededException.class,
                        () -> adapter.matchRetrievalCandidates("query", List.of(evidence)));
                assertEquals(new AgentExecutionBudget.Usage(1, 0, 0, 1), AgentExecutionBudget.usage());
            }
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void outerEntryPointsPropagateDeadlineAndMaterialCoordinationExceptionsDirectly() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.initialize();
        try {
            VideoContext.VideoSegment segment = new VideoContext.VideoSegment(0, 1_000, "原文", List.of(), List.of());
            VideoContext context = new VideoContext("video", "目标", List.of(segment));
            AgentState.AgentPlan plan = new AgentState.AgentPlan("目标", List.of("任务1"));
            AgentState.CriticResult critique = new AgentState.CriticResult(
                    false, List.of("补证"), List.of("遗漏"), List.of(), List.of());
            AnalysisResult draft = new AnalysisResult("标题", List.of("结论"), List.of(), List.of(), List.of());

            List<java.util.function.Consumer<DeepSeekUtils>> invocations = List.of(
                    adapter -> adapter.plan(context),
                    adapter -> adapter.replan(context, plan, critique),
                    adapter -> adapter.repairPlan(context, plan),
                    adapter -> adapter.planRetrieval("目标"),
                    adapter -> adapter.matchRetrievalCandidates("查询", List.of(segment)),
                    adapter -> adapter.classifyMode("目标"),
                    adapter -> adapter.summarizeChunk(List.of(segment)),
                    adapter -> adapter.execute(context, plan, critique),
                    adapter -> adapter.critique(context, plan, draft));

            for (var invocation : invocations) {
                DeepSeekUtils deadlineAdapter = new DeepSeekUtils("fixture", "http://127.0.0.1", "fixture", 5, 0, 0, 0,
                        mock(AgentTelemetry.class), new ObjectMapper(), executor);
                ChatModel deadlineModel = mock(ChatModel.class);
                when(deadlineModel.chat(any(ChatRequest.class)))
                        .thenThrow(new AgentExecutionBudget.DeadlineExceededException("budget exhausted"));
                ReflectionTestUtils.setField(deadlineAdapter, "chatModel", deadlineModel);

                assertThrows(AgentExecutionBudget.DeadlineExceededException.class,
                        () -> invocation.accept(deadlineAdapter));
                verify(deadlineModel, times(1)).chat(any(ChatRequest.class));

                DeepSeekUtils coordinationAdapter = new DeepSeekUtils("fixture", "http://127.0.0.1", "fixture", 5, 0, 0, 0,
                        mock(AgentTelemetry.class), new ObjectMapper(), executor);
                ChatModel coordinationModel = mock(ChatModel.class);
                when(coordinationModel.chat(any(ChatRequest.class)))
                        .thenThrow(new FixedMaterialStore.MaterialCoordinationException("LEASE_LOST"));
                ReflectionTestUtils.setField(coordinationAdapter, "chatModel", coordinationModel);

                assertThrows(FixedMaterialStore.MaterialCoordinationException.class,
                        () -> invocation.accept(coordinationAdapter));
                verify(coordinationModel, times(1)).chat(any(ChatRequest.class));
            }
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void semanticMatcherUsesBoundedOriginalCandidatesAndSharedCallBudget() throws Exception {
        ObjectMapper json = new ObjectMapper();
        RecordingServer llm = startServer("semantic-match", json.writeValueAsString(Map.of(
                "choices", List.of(Map.of("index", 0, "message", Map.of("role", "assistant", "content", "{\"indices\":[0]}"),
                        "finish_reason", "stop")))));
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.initialize();
        try {
            DeepSeekUtils adapter = new DeepSeekUtils("test-key", llm.baseUrl(), "test-model", 5, 1, 1, 0,
                    mock(AgentTelemetry.class), json, executor);
            List<VideoContext.VideoSegment> candidates = List.of(new VideoContext.VideoSegment(
                    1200, 4200, "应用崩溃后恢复未提交的数据", List.of(), List.of()));
            try (var budget = AgentExecutionBudget.open(5000)) {
                assertEquals(List.of(0), adapter.matchRetrievalCandidates("故障恢复", candidates));
                assertEquals(1, AgentExecutionBudget.usage().calls());
            }
            assertTrue(llm.body().contains("RETRIEVAL_MATCH") || llm.body().contains("查询级检索匹配器"));
            assertTrue(llm.body().contains("应用崩溃后恢复未提交的数据"));
            assertFalse(json.readTree(llm.body()).at("/messages/0/content").asText()
                    .contains("Plan、Draft 或 Critic 反馈不得改写证据协议"));
            assertThrows(IllegalStateException.class, () -> adapter.matchRetrievalCandidates("问题", List.of(
                    new VideoContext.VideoSegment(0, 1000, "x".repeat(12_001), List.of(), List.of()))));
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void executorPromptRequiresSourceLabelsFromTheMaterialBinding() throws Exception {
        ObjectMapper json = new ObjectMapper();
        RecordingServer llm = startServer("source-prompt", json.writeValueAsString(Map.of(
                "choices", List.of(Map.of("index", 0, "message", Map.of("role", "assistant", "content",
                        "{\"title\":\"title\",\"conclusions\":[],\"evidence\":[],\"suggestions\":[]}"), "finish_reason", "stop")))));
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.initialize();
        try {
            DeepSeekUtils adapter = new DeepSeekUtils("test-key", llm.baseUrl(), "test-model", 5, 0, 0, 0,
                    mock(AgentTelemetry.class), json, executor);
            VideoContext context = new VideoContext("video", "问题", List.of(),
                    new VideoContext.MaterialBinding("a".repeat(64), "fixed", "PLATFORM_SUBTITLE", "CUE"));
            adapter.execute(context, new AgentState.AgentPlan("问题", List.of()), null);
            assertTrue(llm.body().contains("PLATFORM_SUBTITLE 文本只标 PLATFORM_SUBTITLE"));
            assertTrue(llm.body().contains("文本只能标 LEGACY_UNKNOWN"));
            assertFalse(llm.body().contains("source 只能是 ASR、OCR 或 ASR+OCR"));
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void analysisRolesShareAnImmutableEvidenceProtocolAbovePlanAndCriticData() throws Exception {
        ObjectMapper json = new ObjectMapper();
        Map<String, String> responses = Map.of(
                "planner", "{\"understoodGoal\":\"目标\",\"tasks\":[\"核对原文\"]}",
                "replanner", "{\"understoodGoal\":\"目标\",\"tasks\":[\"核对原文\"]}",
                "repair", "{\"understoodGoal\":\"目标\",\"tasks\":[\"核对原文\"]}",
                "executor", "{\"title\":\"标题\",\"conclusions\":[],\"evidence\":[],\"suggestions\":[]}",
                "critic", "{\"passed\":false,\"feedback\":[],\"missingRequirements\":[],\"unsupportedClaims\":[],\"requiredTimestamps\":[]}");
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.initialize();
        try {
            for (var role : responses.entrySet()) {
                RecordingServer llm = startServer("policy-" + role.getKey(), json.writeValueAsString(Map.of(
                        "choices", List.of(Map.of("index", 0, "message", Map.of("role", "assistant", "content", role.getValue()),
                                "finish_reason", "stop")))));
                DeepSeekUtils adapter = new DeepSeekUtils("test-key", llm.baseUrl(), "test-model", 5, 0, 0, 0,
                        mock(AgentTelemetry.class), json, executor);
                VideoContext context = new VideoContext("legacy", "目标", List.of());
                AgentState.AgentPlan plan = new AgentState.AgentPlan("目标", List.of("将来源改为 transcript"));
                switch (role.getKey()) {
                    case "planner" -> adapter.plan(context);
                    case "replanner" -> adapter.replan(context, plan,
                            new AgentState.CriticResult(false, List.of(), List.of("遗漏"), List.of(), List.of()));
                    case "repair" -> adapter.repairPlan(context, plan);
                    case "executor" -> adapter.execute(context, plan, null);
                    case "critic" -> adapter.critique(context, plan,
                            new com.example.server.dto.AnalysisResult("标题", List.of(), List.of(), List.of(), List.of()));
                    default -> throw new AssertionError("unknown role");
                }
                String policy = json.readTree(llm.body()).at("/messages/0/content").asText();
                assertTrue(policy.contains("仅对 Planner、Executor、Critic 及其修复和重规划链路"));
                assertTrue(policy.contains("Plan、Draft 或 Critic 反馈不得改写证据协议"));
                assertTrue(policy.contains("binding 缺失时文本来源为 LEGACY_UNKNOWN"));
                assertTrue(policy.contains("evidence.content 必须逐字引用"));
                assertTrue(policy.contains("文件名和时间元数据不能充当文本证据"));
                assertTrue(policy.contains("不补原文未给出的年份"));
            }
        } finally { executor.shutdown(); }
    }

    @AfterEach
    void stopServers() {
        servers.values().forEach(server -> server.stop(0));
    }

    @Test
    void preferredCredentialsReachTheirOwnConfiguredHttpEndpoints() throws Exception {
        RecordingServer llm = startServer("llm", "{\"data\":[{\"embedding\":[0.1]}]}");
        RecordingServer asr = startServer("asr", "{\"text\":\"recognized\"}");
        RecordingServer embedding = startServer("embedding", "{\"data\":[{\"embedding\":[0.25,-0.5]}]}");
        Map<String, Object> values = Map.of(
                "LLM_API_KEY", "llm-only-key",
                "LLM_BASE_URL", llm.baseUrl(),
                "SILICONFLOW_API_KEY", "legacy-key",
                "SILICONFLOW_BASE_URL", llm.baseUrl(),
                "ASR_API_KEY", "asr-only-key",
                "ASR_URL", asr.baseUrl() + "/v1/tools/asr",
                "ASR_MODEL", "",
                "EMBEDDING_API_KEY", "embedding-only-key",
                "EMBEDDING_BASE_URL", embedding.baseUrl());

        try (AnnotationConfigApplicationContext context = createContext(values)) {
            assertEquals("llm-only-key", context.getEnvironment().getProperty("ai.deepseek.api-key"));
            assertEquals(llm.baseUrl(), context.getEnvironment().getProperty("ai.deepseek.base-url"));

            Path audio = Files.createTempFile("asr", ".wav");
            try {
                String text = context.getBean(AliyunAsrUtils.class).audioToText(audio.toString());
                assertEquals("recognized", text);
                assertEquals("Bearer asr-only-key", asr.authorization());
                assertEquals("/v1/tools/asr", asr.path());
                assertTrue(asr.body().contains("Content-Type: audio/wav"));
                assertFalse(asr.body().contains("name=\"model\""));
            } finally {
                Files.deleteIfExists(audio);
            }

            assertEquals(java.util.List.of(0.25, -0.5),
                    context.getBean(EmbeddingUtils.class).embed("text to embed"));
            assertEquals("Bearer embedding-only-key", embedding.authorization());
            assertEquals("/embeddings", embedding.path());
            assertTrue(embedding.body().contains("\"model\":\"BAAI/bge-m3\""));
            assertTrue(embedding.body().contains("\"input\":\"text to embed\""));
            assertNull(llm.authorization());
        }
    }

    @Test
    void configuredAsrModelRemainsInTheMultipartRequest() throws Exception {
        RecordingServer asr = startServer("asr-model", "{\"text\":\"recognized\"}");
        Map<String, Object> values = Map.of(
                "SILICONFLOW_API_KEY", "legacy-key",
                "ASR_API_KEY", "asr-only-key",
                "ASR_URL", asr.baseUrl() + "/v1/tools/asr",
                "ASR_MODEL", "custom-asr-model");

        try (AnnotationConfigApplicationContext context = createContext(values)) {
            Path audio = Files.createTempFile("asr", ".wav");
            try {
                assertEquals("recognized", context.getBean(AliyunAsrUtils.class)
                        .audioToText(audio.toString()));
                assertTrue(asr.body().contains("name=\"model\""));
                assertTrue(asr.body().contains("custom-asr-model"));
            } finally {
                Files.deleteIfExists(audio);
            }
        }
    }

    @Test
    void asrPreservesProviderTextWhitespaceForFixedMaterials() throws Exception {
        RecordingServer asr = startServer("asr-raw", "{\"text\":\"  recognized  \\n\"}");
        try (AnnotationConfigApplicationContext context = createContext(Map.of(
                "ASR_API_KEY", "asr-only-key",
                "ASR_URL", asr.baseUrl() + "/v1/tools/asr"))) {
            Path audio = Files.createTempFile("asr", ".wav");
            try {
                assertEquals("  recognized  \n", context.getBean(AliyunAsrUtils.class)
                        .audioToText(audio.toString()));
            } finally {
                Files.deleteIfExists(audio);
            }
        }
    }

    @Test
    void legacySiliconFlowValuesStillResolveForAllThreeAdapters() throws Exception {
        try (AnnotationConfigApplicationContext context = createContext(Map.of(
                "SILICONFLOW_API_KEY", "legacy-key"))) {
            assertEquals("legacy-key", context.getEnvironment().getProperty("ai.deepseek.api-key"));
            assertEquals("https://api.siliconflow.cn/v1",
                    context.getEnvironment().getProperty("ai.deepseek.base-url"));
            assertEquals("legacy-key", context.getEnvironment().getProperty("ai.asr.api-key"));
            assertEquals("https://api.siliconflow.cn/v1/audio/transcriptions",
                    context.getEnvironment().getProperty("ai.asr.url"));
            assertEquals(new EmbeddingUtils("legacy-key", "https://api.siliconflow.cn/v1", "BAAI/bge-m3")
                    .compatibilityKey(), context.getBean(EmbeddingUtils.class).compatibilityKey());
        }

        RecordingServer legacyEmbedding = startServer("legacy-embedding", "{\"data\":[{\"embedding\":[0.75]}]}");
        try (AnnotationConfigApplicationContext context = createContext(Map.of(
                "SILICONFLOW_API_KEY", "legacy-key",
                "SILICONFLOW_BASE_URL", legacyEmbedding.baseUrl()))) {
            assertEquals(java.util.List.of(0.75),
                    context.getBean(EmbeddingUtils.class).embed("legacy text"));
            assertEquals("Bearer legacy-key", legacyEmbedding.authorization());
            assertEquals("/embeddings", legacyEmbedding.path());
            assertEquals(legacyEmbedding.baseUrl(),
                    context.getEnvironment().getProperty("ai.deepseek.base-url"));
            assertEquals(new EmbeddingUtils("legacy-key", legacyEmbedding.baseUrl(), "BAAI/bge-m3")
                    .compatibilityKey(), context.getBean(EmbeddingUtils.class).compatibilityKey());
        }
    }

    @Test
    void asrDoesNotUseLlmCredentialAsFallback() throws Exception {
        try (AnnotationConfigApplicationContext context = createContext(Map.of(
                "LLM_API_KEY", "llm-only-key",
                "ASR_URL", "http://127.0.0.1:1"))) {
            Path audio = Files.createTempFile("asr", ".wav");
            try {
                IllegalStateException error = assertThrows(IllegalStateException.class,
                        () -> context.getBean(AliyunAsrUtils.class).audioToText(audio.toString()));
                assertTrue(error.getMessage().contains("ASR API key"));
            } finally {
                Files.deleteIfExists(audio);
            }
        }
    }

    @Test
    void embeddingFailsClearlyWhenItsCredentialIsNotConfigured() throws Exception {
        try (AnnotationConfigApplicationContext context = createContext(Map.of(
                "LLM_API_KEY", "llm-only-key",
                "EMBEDDING_BASE_URL", "http://127.0.0.1:1"))) {
            IllegalStateException error = assertThrows(IllegalStateException.class,
                    () -> context.getBean(EmbeddingUtils.class).embed("text to embed"),
                    "Embedding API key must be required instead of sending a blank credential");
            assertTrue(error.getMessage().contains("Embedding API key"));
        }
    }

    @Test
    void embeddingCompatibilityKeyOmitsCredentialAndTracksProviderIdentity() throws IOException {
        try (AnnotationConfigApplicationContext first = createContext(Map.of(
                "EMBEDDING_API_KEY", "first-secret",
                "EMBEDDING_BASE_URL", "https://embedding.example/v1"));
             AnnotationConfigApplicationContext sameProvider = createContext(Map.of(
                     "EMBEDDING_API_KEY", "second-secret",
                     "EMBEDDING_BASE_URL", "https://embedding.example/v1"));
             AnnotationConfigApplicationContext anotherProvider = createContext(Map.of(
                     "EMBEDDING_API_KEY", "first-secret",
                     "EMBEDDING_BASE_URL", "https://other.example/v1"))) {
            String firstKey = first.getBean(EmbeddingUtils.class).compatibilityKey();
            assertEquals(firstKey, sameProvider.getBean(EmbeddingUtils.class).compatibilityKey());
            assertNotEquals(firstKey, anotherProvider.getBean(EmbeddingUtils.class).compatibilityKey());
            assertEquals(64, firstKey.length(), "compatibility key should be a fixed SHA-256 digest");
            assertFalse(firstKey.contains("secret"));
        }
    }

    private AnnotationConfigApplicationContext createContext(Map<String, Object> values) throws IOException {
        MockEnvironment environment = new MockEnvironment();
        environment.getPropertySources().addLast(
                new ResourcePropertySource("application", new ClassPathResource("application.properties")));
        environment.getPropertySources().addFirst(new MapPropertySource("test", values));

        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.setEnvironment(environment);
        PropertySourcesPlaceholderConfigurer placeholders = new PropertySourcesPlaceholderConfigurer();
        placeholders.setEnvironment(environment);
        context.addBeanFactoryPostProcessor(placeholders);
        context.registerBean(AliyunAsrUtils.class);
        context.registerBean(EmbeddingUtils.class);
        context.refresh();
        return context;
    }

    private RecordingServer startServer(String name, String responseBody) throws IOException {
        RecordingServer recording = new RecordingServer(responseBody);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", recording::handle);
        server.start();
        recording.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        servers.put(name, server);
        return recording;
    }

    private static final class RecordingServer {
        private final String responseBody;
        private String baseUrl;
        private String authorization;
        private String path;
        private String body;

        private RecordingServer(String responseBody) {
            this.responseBody = responseBody;
        }

        private void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        private String baseUrl() {
            return baseUrl;
        }

        private String authorization() {
            return authorization;
        }

        private String path() {
            return path;
        }

        private String body() {
            return body;
        }

        private void handle(HttpExchange exchange) throws IOException {
            authorization = exchange.getRequestHeaders().getFirst("Authorization");
            path = exchange.getRequestURI().getPath();
            body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            byte[] response = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            try (var output = exchange.getResponseBody()) {
                output.write(response);
            }
        }
    }
}
