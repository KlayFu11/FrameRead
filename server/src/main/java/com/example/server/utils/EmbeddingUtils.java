package com.example.server.utils;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.example.server.service.AgentExecutionBudget;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

@Component
public class EmbeddingUtils {

    private static final int MAX_INPUT_CHARS = 20_000;
    private static final int MAX_VECTOR_DIMENSION = 16_384;
    private static final long DEFAULT_CONNECT_TIMEOUT_MS = 30_000;
    private static final long DEFAULT_READ_TIMEOUT_MS = 120_000;

    private final String apiKey;
    private final String baseUrl;
    private final String model;
    private final double inputPricePerMillion;
    private final ObjectProvider<com.example.server.service.AgentTelemetry> telemetryProvider;

    private final OkHttpClient client;

    /** 兼容未接入预算/遥测的旧调用方。 */
    public EmbeddingUtils(String apiKey, String baseUrl, String model) {
        this(apiKey, baseUrl, model, 0, 0, null);
    }

    @Autowired
    public EmbeddingUtils(@Value("${ai.embedding.api-key}") String apiKey,
                          @Value("${ai.embedding.base-url}") String baseUrl,
                          @Value("${ai.embedding.model:BAAI/bge-m3}") String model,
                          @Value("${ai.embedding.input-price-per-million:0}") double inputPricePerMillion,
                          @Value("${agent.budget.max-estimated-cost:0}") double maxEstimatedCost,
                          ObjectProvider<com.example.server.service.AgentTelemetry> telemetryProvider) {
        this(apiKey, baseUrl, model, inputPricePerMillion, maxEstimatedCost, telemetryProvider, new OkHttpClient());
    }

    EmbeddingUtils(String apiKey, String baseUrl, String model, double inputPricePerMillion,
                   double maxEstimatedCost, ObjectProvider<com.example.server.service.AgentTelemetry> telemetryProvider,
                   OkHttpClient client) {
        if (inputPricePerMillion < 0) {
            throw new IllegalArgumentException("Embedding Token 单价不能为负数");
        }
        if (maxEstimatedCost > 0 && inputPricePerMillion == 0) {
            throw new IllegalArgumentException("启用 Agent 成本预算时必须配置 Embedding Token 单价");
        }
        this.apiKey = apiKey;
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.model = model;
        this.inputPricePerMillion = inputPricePerMillion;
        this.telemetryProvider = telemetryProvider;
        this.client = client;
    }

    public List<Double> embed(String text) {
        if (text == null || text.isBlank()) return List.of();
        if (text.length() > MAX_INPUT_CHARS) {
            throw new IllegalArgumentException("Embedding 输入超过长度限制");
        }
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("Embedding API key is not configured");
        }
        boolean requestStarted = false;
        boolean usageAccountingStarted = false;
        try {
            long remainingMs = AgentExecutionBudget.remainingMillis();
            long callTimeoutMs = Math.min(DEFAULT_READ_TIMEOUT_MS, remainingMs);
            long connectTimeoutMs = Math.min(DEFAULT_CONNECT_TIMEOUT_MS, callTimeoutMs);
            if (callTimeoutMs < 1 || connectTimeoutMs < 1) {
                throw new AgentExecutionBudget.DeadlineExceededException("Embedding 已耗尽执行时长预算");
            }
            AgentExecutionBudget.recordCall("embedding");
            incrementTelemetry("embeddingCalls", 1);
            JSONObject requestJson = new JSONObject();
            requestJson.put("model", model);
            requestJson.put("input", text);

            Request request = new Request.Builder()
                    .url(baseUrl + "/embeddings")
                    .addHeader("Authorization", "Bearer " + apiKey)
                    .post(RequestBody.create(
                            requestJson.toString(),
                            MediaType.parse("application/json; charset=utf-8")
                    ))
                    .build();

            OkHttpClient boundedClient = client.newBuilder()
                    .callTimeout(Duration.ofMillis(callTimeoutMs))
                    .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                    .readTimeout(Duration.ofMillis(callTimeoutMs))
                    .build();
            requestStarted = true;
            try (Response response = boundedClient.newCall(request).execute()) {
                if (!response.isSuccessful() || response.body() == null) {
                    throw new IllegalStateException("Embedding API failed: " + response.code());
                }
                JSONObject json = JSON.parseObject(response.body().string());
                JSONArray data = json.getJSONArray("data");
                if (data == null || data.isEmpty()) throw new IllegalStateException("Embedding data is empty");
                JSONArray values = data.getJSONObject(0).getJSONArray("embedding");
                if (values == null || values.isEmpty() || values.size() > MAX_VECTOR_DIMENSION) {
                    throw new IllegalStateException("Embedding vector dimension is invalid");
                }
                List<Double> embedding = new ArrayList<>(values.size());
                for (Object value : values) {
                    if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue())) {
                        throw new IllegalStateException("Embedding 返回非有限向量");
                    }
                    embedding.add(number.doubleValue());
                }
                long estimatedTokens = estimateTokens(text);
                double estimatedCost = estimatedTokens * inputPricePerMillion / 1_000_000D;
                boolean knownCost = inputPricePerMillion > 0;
                usageAccountingStarted = true;
                try {
                    AgentExecutionBudget.recordUsage("embedding", estimatedTokens, estimatedCost, knownCost);
                } finally {
                    recordTelemetryUsage(estimatedTokens, estimatedCost, knownCost);
                }
                AgentExecutionBudget.check("Embedding");
                return embedding;
            }
        } catch (AgentExecutionBudget.DeadlineExceededException e) {
            throw e;
        } catch (Exception e) {
            if (!usageAccountingStarted) {
                if (requestStarted) {
                    recordTelemetryUsage(0, 0, false);
                    AgentExecutionBudget.recordUnknown("embedding");
                } else {
                    AgentExecutionBudget.recordNotSent("embedding");
                }
            }
            incrementTelemetry("embeddingFailures", 1);
            throw new IllegalStateException("Embedding 生成失败", e);
        }
    }

    /** 不包含 API key 的稳定适配器身份，用于派生版本兼容性校验。 */
    public String compatibilityKey() {
        String stableBase = baseUrl.replaceFirst("[?#].*$", "");
        try {
            URI uri = URI.create(stableBase);
            stableBase = new URI(uri.getScheme(), null, uri.getHost(), uri.getPort(), uri.getPath(), null, null)
                    .toString();
        } catch (Exception ignored) {
            // 配置校验在 HTTP 调用时执行；此处保留无凭据的原始地址作为兼容键输入。
        }
        return sha256(model + "\n" + stableBase);
    }

    private String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte item : digest) result.append(String.format("%02x", item));
            return result.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺少 SHA-256", e);
        }
    }

    private long estimateTokens(String value) {
        long nonAscii = value.codePoints().filter(codePoint -> codePoint > 127).count();
        long ascii = value.codePointCount(0, value.length()) - nonAscii;
        return Math.max(1, nonAscii + (ascii + 3) / 4);
    }

    private com.example.server.service.AgentTelemetry telemetry() {
        return telemetryProvider == null ? null : telemetryProvider.getIfAvailable();
    }

    private void incrementTelemetry(String metric, long amount) {
        com.example.server.service.AgentTelemetry telemetry = telemetry();
        if (telemetry != null) telemetry.incrementCurrent(metric, amount);
    }

    private void recordTelemetryUsage(long estimatedTokens, double estimatedCost, boolean known) {
        com.example.server.service.AgentTelemetry telemetry = telemetry();
        if (telemetry != null) telemetry.recordUsage("embedding", estimatedTokens, estimatedCost, known);
    }
}
