package com.example.server.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.example.server.dto.RetrievalBinding;
import com.example.server.dto.VideoChunk;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
public class QdrantVectorStore {

    private static final MediaType JSON_MEDIA_TYPE = MediaType.parse("application/json; charset=utf-8");

    private final boolean enabled;
    private final String baseUrl;
    private final String apiKey;
    private final String collection;
    private final AtomicBoolean collectionReady = new AtomicBoolean();
    private volatile Integer collectionDimension;
    private final OkHttpClient client = new OkHttpClient.Builder()
            .callTimeout(20, TimeUnit.SECONDS)
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build();

    public QdrantVectorStore(@Value("${vector.qdrant.enabled:true}") boolean enabled,
                             @Value("${vector.qdrant.url:http://localhost:6333}") String baseUrl,
                             @Value("${vector.qdrant.api-key:}") String apiKey,
                             @Value("${vector.qdrant.collection:video_chunks}") String collection) {
        if (!collection.matches("[A-Za-z0-9_-]{1,128}")) {
            throw new IllegalArgumentException("Qdrant collection name is invalid");
        }
        this.enabled = enabled;
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.apiKey = apiKey;
        this.collection = collection;
    }

    /** 仅供没有新绑定的历史 context 兼容；新快照生产路径必须调用绑定重载。 */
    public void upsert(Long mediaId, List<VideoChunk> chunks) {
        if (!enabled) return;
        List<VideoChunk> vectorized = chunks.stream().filter(chunk -> !chunk.embedding().isEmpty()).toList();
        if (vectorized.isEmpty()) return;
        try {
            ensureCollection(vectorized.get(0).embedding().size());
            JSONArray points = new JSONArray();
            for (VideoChunk chunk : vectorized) {
                JSONObject payload = new JSONObject();
                payload.put("mediaId", mediaId);
                payload.put("startMs", chunk.startTime());
                payload.put("endMs", chunk.endTime());

                JSONObject point = new JSONObject();
                point.put("id", pointId(mediaId, chunk));
                point.put("vector", chunk.embedding());
                point.put("payload", payload);
                points.add(point);
            }
            JSONObject body = new JSONObject();
            body.put("points", points);
            execute(new Request.Builder()
                    .url(baseUrl + "/collections/" + collection + "/points?wait=true")
                    .put(RequestBody.create(body.toString(), JSON_MEDIA_TYPE)));
        } catch (RuntimeException e) {
            collectionReady.set(false);
            if (e instanceof AgentExecutionBudget.DeadlineExceededException deadline) throw deadline;
            throw new IllegalStateException("Qdrant 分段向量写入失败", e);
        }
    }

    /** 写入带完整来源绑定的索引代次；旧 media-only API 仅为兼容保留。 */
    public void upsert(RetrievalBinding binding, List<VideoChunk> chunks) {
        requireBinding(binding);
        if (!enabled) return;
        if (chunks == null || chunks.isEmpty()) return;
        if (chunks.stream().anyMatch(chunk -> chunk == null || chunk.embedding().isEmpty())) {
            throw new IllegalArgumentException("Qdrant 向量批次不完整");
        }
        List<VideoChunk> vectorized = List.copyOf(chunks);
        int dimension = validateVectors(vectorized);
        try {
            ensureCollection(dimension);
            JSONArray points = new JSONArray();
            for (VideoChunk chunk : vectorized) {
                JSONObject point = new JSONObject();
                point.put("id", pointId(binding, chunk));
                point.put("vector", chunk.embedding());
                point.put("payload", bindingPayload(binding, chunk));
                points.add(point);
            }
            JSONObject body = new JSONObject();
            body.put("points", points);
            execute(new Request.Builder()
                    .url(baseUrl + "/collections/" + collection + "/points?wait=true")
                    .put(RequestBody.create(body.toString(), JSON_MEDIA_TYPE)));
        } catch (RuntimeException e) {
            collectionReady.set(false);
            if (e instanceof AgentExecutionBudget.DeadlineExceededException deadline) throw deadline;
            throw new IllegalStateException("Qdrant 分段向量写入失败", e);
        }
    }

    /** 仅供 legacy context 的同媒体兼容读取；新快照禁止使用 media-only 查询。 */
    public List<VectorHit> search(Long mediaId, List<Double> queryEmbedding, int limit) {
        if (!enabled || queryEmbedding.isEmpty()) return List.of();
        try {
            ensureCollection(queryEmbedding.size());
            JSONObject match = new JSONObject();
            match.put("value", mediaId);
            JSONObject condition = new JSONObject();
            condition.put("key", "mediaId");
            condition.put("match", match);
            JSONObject filter = new JSONObject();
            filter.put("must", List.of(condition));

            JSONObject body = new JSONObject();
            body.put("query", queryEmbedding);
            body.put("filter", filter);
            body.put("limit", limit);
            body.put("with_payload", true);
            String response = execute(new Request.Builder()
                    .url(baseUrl + "/collections/" + collection + "/points/query")
                    .post(RequestBody.create(body.toString(), JSON_MEDIA_TYPE)));

            JSONObject result = JSON.parseObject(response).getJSONObject("result");
            JSONArray points = result == null ? null : result.getJSONArray("points");
            if (points == null) return List.of();
            List<VectorHit> hits = new ArrayList<>(points.size());
            for (int i = 0; i < points.size(); i++) {
                JSONObject point = points.getJSONObject(i);
                JSONObject payload = point.getJSONObject("payload");
                if (payload == null) continue;
                hits.add(new VectorHit(
                        payload.getLongValue("startMs"),
                        payload.getLongValue("endMs"),
                        point.getDoubleValue("score")));
            }
            return hits;
        } catch (RuntimeException e) {
            collectionReady.set(false);
            if (e instanceof AgentExecutionBudget.DeadlineExceededException deadline) throw deadline;
            throw new IllegalStateException("Qdrant 语义检索失败", e);
        }
    }

    /** 只查询已存在的 collection；查询路径绝不创建 collection 或写入 Qdrant。 */
    public List<VectorHit> search(RetrievalBinding binding, List<Double> queryEmbedding, int limit) {
        requireBinding(binding);
        if (!enabled || queryEmbedding == null || queryEmbedding.isEmpty()) return List.of();
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("Qdrant 查询数量超出范围");
        validateVector(queryEmbedding);
        try {
            ensureCollectionForRead(queryEmbedding.size());
            JSONArray must = new JSONArray();
            must.add(matchCondition("mediaId", binding.mediaId()));
            must.add(matchCondition("fingerprint", binding.fingerprint()));
            must.add(matchCondition("derivationVersion", binding.version()));
            must.add(matchCondition("generation", binding.generation()));
            JSONObject filter = new JSONObject();
            filter.put("must", must);
            JSONObject body = new JSONObject();
            body.put("query", queryEmbedding);
            body.put("filter", filter);
            body.put("limit", limit);
            body.put("with_payload", true);
            String response = execute(new Request.Builder()
                    .url(baseUrl + "/collections/" + collection + "/points/query")
                    .post(RequestBody.create(body.toString(), JSON_MEDIA_TYPE)));
            JSONObject result = JSON.parseObject(response).getJSONObject("result");
            JSONArray points = result == null ? null : result.getJSONArray("points");
            if (points == null) return List.of();
            List<VectorHit> hits = new ArrayList<>(points.size());
            for (int i = 0; i < points.size(); i++) {
                JSONObject point = points.getJSONObject(i);
                JSONObject payload = point.getJSONObject("payload");
                if (!matchesBinding(payload, binding)) continue;
                hits.add(new VectorHit(payload.getLongValue("startMs"), payload.getLongValue("endMs"),
                        point.getDoubleValue("score")));
            }
            return hits;
        } catch (RuntimeException e) {
            collectionReady.set(false);
            if (e instanceof AgentExecutionBudget.DeadlineExceededException deadline) throw deadline;
            throw new IllegalStateException("Qdrant 语义检索失败", e);
        }
    }

    /** 定向维护按精确 point id 核对整代数据，不以近似 TopK 命中证明完整。 */
    public boolean containsAll(RetrievalBinding binding, List<VideoChunk> chunks) {
        requireBinding(binding);
        if (!enabled || chunks == null || chunks.isEmpty()) return false;
        Set<String> expectedIds = new java.util.LinkedHashSet<>();
        for (VideoChunk chunk : chunks) expectedIds.add(pointId(binding, chunk));
        JSONObject body = new JSONObject();
        body.put("ids", expectedIds);
        body.put("with_payload", true);
        body.put("with_vector", false);
        try {
            HttpResult response = executeRequest(new Request.Builder()
                    .url(baseUrl + "/collections/" + collection + "/points")
                    .post(RequestBody.create(body.toString(), JSON_MEDIA_TYPE)));
            if (response.code() == 404) return false;
            if (!response.successful()) {
                throw new IllegalStateException("Qdrant generation lookup failed: " + response.code());
            }
            JSONArray points = JSON.parseObject(response.body()).getJSONArray("result");
            if (points == null) return false;
            Set<String> found = new HashSet<>();
            for (int i = 0; i < points.size(); i++) {
                JSONObject point = points.getJSONObject(i);
                if (point == null || !expectedIds.contains(point.getString("id"))
                        || !matchesBinding(point.getJSONObject("payload"), binding)) return false;
                found.add(point.getString("id"));
            }
            return found.equals(expectedIds);
        } catch (RuntimeException e) {
            if (e instanceof AgentExecutionBudget.DeadlineExceededException deadline) throw deadline;
            throw new IllegalStateException("Qdrant 索引代次完整性核对失败", e);
        }
    }

    /** 媒体删除兼容清理；活媒体代次退役必须使用 {@link #deleteGeneration(RetrievalBinding)}。 */
    public void deleteMedia(Long mediaId) {
        if (!enabled) return;
        try {
            JSONObject match = new JSONObject();
            match.put("value", mediaId);
            JSONObject condition = new JSONObject();
            condition.put("key", "mediaId");
            condition.put("match", match);
            JSONObject filter = new JSONObject();
            filter.put("must", List.of(condition));
            JSONObject body = new JSONObject();
            body.put("filter", filter);
            executeCleanup(new Request.Builder()
                    .url(baseUrl + "/collections/" + collection + "/points/delete?wait=true")
                    .post(RequestBody.create(body.toString(), JSON_MEDIA_TYPE)));
        } catch (RuntimeException e) {
            if (e instanceof AgentExecutionBudget.DeadlineExceededException deadline) throw deadline;
            throw new IllegalStateException("Qdrant 媒体清理失败", e);
        }
    }

    /** 删除一个已退役的索引代次；collection 不存在视为已完成。 */
    public void deleteGeneration(RetrievalBinding binding) {
        requireBinding(binding);
        if (!enabled) return;
        JSONArray must = new JSONArray();
        must.add(matchCondition("mediaId", binding.mediaId()));
        must.add(matchCondition("fingerprint", binding.fingerprint()));
        must.add(matchCondition("derivationVersion", binding.version()));
        must.add(matchCondition("generation", binding.generation()));
        JSONObject filter = new JSONObject();
        filter.put("must", must);
        JSONObject body = new JSONObject();
        body.put("filter", filter);
        try {
            executeCleanup(new Request.Builder()
                    .url(baseUrl + "/collections/" + collection + "/points/delete?wait=true")
                    .post(RequestBody.create(body.toString(), JSON_MEDIA_TYPE)));
        } catch (RuntimeException e) {
            if (e instanceof AgentExecutionBudget.DeadlineExceededException deadline) throw deadline;
            throw new IllegalStateException("Qdrant 索引代次清理失败", e);
        }
    }

    public boolean enabled() {
        return enabled;
    }

    private void executeCleanup(Request.Builder request) {
        HttpResult response = executeRequest(request);
        if (!response.successful() && response.code() != 404) {
            throw new IllegalStateException("Qdrant cleanup failed: " + response.code());
        }
    }

    private void ensureCollection(int vectorSize) {
        if (collectionReady.get()) {
            if (collectionDimension != null && collectionDimension != vectorSize) {
                throw new IllegalStateException("Qdrant collection dimension mismatch: expected "
                        + vectorSize + ", actual " + collectionDimension);
            }
            return;
        }
        synchronized (collectionReady) {
            if (collectionReady.get()) return;
            Request.Builder lookup = request(baseUrl + "/collections/" + collection).get();
            HttpResult response = executeRequest(lookup);
            if (response.successful()) {
                int actualDimension = collectionDimension(response.body());
                if (actualDimension != vectorSize) {
                    throw new IllegalStateException("Qdrant collection dimension mismatch: expected "
                            + vectorSize + ", actual " + actualDimension);
                }
                collectionDimension = actualDimension;
                collectionReady.set(true);
                return;
            }
            if (response.code() != 404) {
                throw new IllegalStateException("Qdrant collection lookup failed: " + response.code());
            }

            JSONObject vectors = new JSONObject();
            vectors.put("size", vectorSize);
            vectors.put("distance", "Cosine");
            JSONObject body = new JSONObject();
            body.put("vectors", vectors);
            execute(request(baseUrl + "/collections/" + collection)
                    .put(RequestBody.create(body.toString(), JSON_MEDIA_TYPE)));
            collectionDimension = vectorSize;
            collectionReady.set(true);
        }
    }

    private void ensureCollectionForRead(int vectorSize) {
        Request.Builder lookup = request(baseUrl + "/collections/" + collection).get();
        HttpResult response = executeRequest(lookup);
        if (response.code() == 404) throw new IllegalStateException("Qdrant collection unavailable");
        if (!response.successful()) {
            throw new IllegalStateException("Qdrant collection lookup failed: " + response.code());
        }
        int actualDimension = collectionDimension(response.body());
        if (actualDimension != vectorSize) {
            throw new IllegalStateException("Qdrant collection dimension mismatch: expected "
                    + vectorSize + ", actual " + actualDimension);
        }
        collectionDimension = actualDimension;
    }

    private String execute(Request.Builder request) {
        HttpResult response = executeRequest(request);
        if (!response.successful()) {
            throw new IllegalStateException("Qdrant API failed: " + response.code() + " " + response.body());
        }
        return response.body();
    }

    /** 每次请求重新计算剩余时间，collection 探测也不能绕过阶段期限。 */
    private HttpResult executeRequest(Request.Builder request) {
        long remainingMs = AgentExecutionBudget.remainingMillis();
        long timeoutMs = Math.min(client.callTimeoutMillis(), remainingMs);
        long started = System.nanoTime();
        var call = client.newCall(withApiKey(request).build());
        call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS);
        try (Response response = call.execute()) {
            String body = response.body() == null ? "" : response.body().string();
            AgentExecutionBudget.check("Qdrant");
            return new HttpResult(response.code(), body);
        } catch (IOException e) {
            AgentExecutionBudget.check("Qdrant");
            // remainingMillis 向下取整，预算限制的 callTimeout 可能比真实期限略早触发。
            if (remainingMs < client.callTimeoutMillis() && e instanceof InterruptedIOException
                    && System.nanoTime() - started >= TimeUnit.MILLISECONDS.toNanos(timeoutMs)) {
                var deadline = new AgentExecutionBudget.DeadlineExceededException("Qdrant 请求超过阶段剩余时间预算");
                deadline.initCause(e);
                throw deadline;
            }
            throw new IllegalStateException("Qdrant request failed", e);
        }
    }

    private record HttpResult(int code, String body) {
        boolean successful() { return code >= 200 && code < 300; }
    }

    private Request.Builder request(String url) {
        return withApiKey(new Request.Builder().url(url));
    }

    private Request.Builder withApiKey(Request.Builder request) {
        if (!apiKey.isBlank()) request.header("api-key", apiKey);
        return request;
    }

    private String pointId(Long mediaId, VideoChunk chunk) {
        String source = mediaId + ":" + chunk.startTime() + ":" + chunk.endTime();
        return UUID.nameUUIDFromBytes(source.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private String pointId(RetrievalBinding binding, VideoChunk chunk) {
        String source = binding.mediaId() + ":" + binding.fingerprint() + ":" + binding.version()
                + ":" + binding.generation() + ":" + chunk.startTime() + ":" + chunk.endTime();
        return UUID.nameUUIDFromBytes(source.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private JSONObject bindingPayload(RetrievalBinding binding, VideoChunk chunk) {
        JSONObject payload = new JSONObject();
        payload.put("mediaId", binding.mediaId());
        payload.put("fingerprint", binding.fingerprint());
        payload.put("derivationVersion", binding.version());
        payload.put("generation", binding.generation());
        payload.put("startMs", chunk.startTime());
        payload.put("endMs", chunk.endTime());
        return payload;
    }

    private JSONObject matchCondition(String key, Object value) {
        JSONObject match = new JSONObject();
        match.put("value", value);
        JSONObject condition = new JSONObject();
        condition.put("key", key);
        condition.put("match", match);
        return condition;
    }

    private boolean matchesBinding(JSONObject payload, RetrievalBinding binding) {
        return payload != null
                && binding.mediaId().longValue() == payload.getLongValue("mediaId")
                && binding.fingerprint().equals(payload.getString("fingerprint"))
                && binding.version().equals(payload.getString("derivationVersion"))
                && binding.generation().equals(payload.getString("generation"));
    }

    private int validateVectors(List<VideoChunk> chunks) {
        int dimension = chunks.get(0).embedding().size();
        for (VideoChunk chunk : chunks) {
            if (chunk.embedding().size() != dimension) {
                throw new IllegalArgumentException("Qdrant 向量维度不一致");
            }
            validateVector(chunk.embedding());
        }
        return dimension;
    }

    private void validateVector(List<Double> vector) {
        if (vector == null || vector.isEmpty() || vector.size() > 16_384) {
            throw new IllegalArgumentException("向量维度无效");
        }
        if (vector.stream().anyMatch(value -> value == null || !Double.isFinite(value))) {
            throw new IllegalArgumentException("向量包含非有限值");
        }
    }

    private void requireBinding(RetrievalBinding binding) {
        if (binding == null) throw new IllegalArgumentException("检索绑定不能为空");
    }

    private int collectionDimension(String response) {
        JSONObject root = JSON.parseObject(response);
        JSONObject result = root == null ? null : root.getJSONObject("result");
        JSONObject config = result == null ? null : result.getJSONObject("config");
        JSONObject params = config == null ? null : config.getJSONObject("params");
        Object size = params == null ? null : params.get("size");
        if (size == null && params != null) {
            Object vectors = params.get("vectors");
            if (vectors instanceof JSONObject vectorConfig) {
                size = vectorConfig.get("size");
            }
        }
        if (!(size instanceof Number number) || number.intValue() < 1) {
            throw new IllegalStateException("Qdrant collection dimension unavailable");
        }
        return number.intValue();
    }

    public record VectorHit(long startMs, long endMs, double score) {
    }
}
