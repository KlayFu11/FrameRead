package com.example.server.utils;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.support.PropertySourcesPlaceholderConfigurer;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.ResourcePropertySource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelAdaptersTest {

    private final Map<String, HttpServer> servers = new HashMap<>();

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
            assertEquals("legacy-key", context.getEnvironment().getProperty("ai.embedding.api-key"));
            assertEquals("https://api.siliconflow.cn/v1",
                    context.getEnvironment().getProperty("ai.embedding.base-url"));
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
            assertEquals(legacyEmbedding.baseUrl(),
                    context.getEnvironment().getProperty("ai.embedding.base-url"));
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
