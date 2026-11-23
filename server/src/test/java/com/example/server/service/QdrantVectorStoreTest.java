package com.example.server.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.example.server.dto.RetrievalBinding;
import com.example.server.dto.VideoChunk;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QdrantVectorStoreTest {

    private static final RetrievalBinding BINDING =
            new RetrievalBinding(7L, "input-fingerprint", "embedding-v1", "generation-1");

    @Test
    void cleanupFailureIsVisibleToTheDurableRetryWorker() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        server.start();
        try {
            QdrantVectorStore store = new QdrantVectorStore(true,
                    "http://127.0.0.1:" + server.getAddress().getPort(), "", "video_chunks");
            assertThrows(IllegalStateException.class, () -> store.deleteMedia(7L));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void cleanupOfAnAbsentCollectionIsAlreadyComplete() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.start();
        try {
            QdrantVectorStore store = new QdrantVectorStore(true,
                    "http://127.0.0.1:" + server.getAddress().getPort(), "", "video_chunks");
            assertDoesNotThrow(() -> store.deleteMedia(7L));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void newQueryDoesNotCreateAnAbsentCollection() throws Exception {
        AtomicInteger gets = new AtomicInteger();
        AtomicInteger writes = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                gets.incrementAndGet();
                respond(exchange, 404, "");
            } else {
                writes.incrementAndGet();
                respond(exchange, 500, "unexpected write");
            }
        });
        server.start();
        try {
            QdrantVectorStore store = new QdrantVectorStore(true,
                    "http://127.0.0.1:" + server.getAddress().getPort(), "", "video_chunks");
            assertThrows(IllegalStateException.class,
                    () -> store.search(BINDING, List.of(0.1, 0.2), 3));
            assertEquals(1, gets.get());
            assertEquals(0, writes.get(), "查询缺少 collection 时不得创建或写入");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void upsertWritesCompleteBindingAndGenerationScopedPointIds() throws Exception {
        AtomicInteger gets = new AtomicInteger();
        AtomicReference<String> firstWrite = new AtomicReference<>();
        AtomicReference<String> secondWrite = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                gets.incrementAndGet();
                respond(exchange, 200,
                        "{\"result\":{\"config\":{\"params\":{\"vectors\":{\"size\":2}}}}}");
            } else if ("PUT".equals(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (firstWrite.get() == null) firstWrite.set(body);
                else secondWrite.set(body);
                respond(exchange, 200, "{\"status\":\"ok\"}");
            } else {
                respond(exchange, 500, "unexpected request");
            }
        });
        server.start();
        try {
            QdrantVectorStore store = new QdrantVectorStore(true,
                    "http://127.0.0.1:" + server.getAddress().getPort(), "", "video_chunks");
            VideoChunk chunk = new VideoChunk(0, 1_000, "summary", List.of(), List.of(),
                    List.of(0.1, 0.2));
            store.upsert(BINDING, List.of(chunk));
            store.upsert(new RetrievalBinding(7L, "input-fingerprint", "embedding-v1", "generation-2"),
                    List.of(chunk));

            JSONObject first = JSON.parseObject(firstWrite.get());
            JSONObject payload = first.getJSONArray("points").getJSONObject(0).getJSONObject("payload");
            assertEquals(7L, payload.getLongValue("mediaId"));
            assertEquals("input-fingerprint", payload.getString("fingerprint"));
            assertEquals("embedding-v1", payload.getString("derivationVersion"));
            assertEquals("generation-1", payload.getString("generation"));

            String firstId = first.getJSONArray("points").getJSONObject(0).getString("id");
            String secondId = JSON.parseObject(secondWrite.get()).getJSONArray("points")
                    .getJSONObject(0).getString("id");
            assertNotEquals(firstId, secondId, "不同 generation 必须使用不同 point id");
            assertEquals(1, gets.get(), "已确认维度后写入不应重复创建 collection");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void queryUsesFourBindingFiltersAndRejectsWrongSourcePayload() throws Exception {
        AtomicReference<String> queryBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                respond(exchange, 200,
                        "{\"result\":{\"config\":{\"params\":{\"vectors\":{\"size\":2}}}}}");
            } else if ("POST".equals(exchange.getRequestMethod())) {
                queryBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                respond(exchange, 200, "{\"result\":{\"points\":["
                        + "{\"payload\":{\"mediaId\":7,\"fingerprint\":\"input-fingerprint\","
                        + "\"derivationVersion\":\"embedding-v1\",\"generation\":\"generation-1\","
                        + "\"startMs\":0,\"endMs\":1000},\"score\":0.9},"
                        + "{\"payload\":{\"mediaId\":7,\"fingerprint\":\"other-input\","
                        + "\"derivationVersion\":\"embedding-v1\",\"generation\":\"generation-1\","
                        + "\"startMs\":1000,\"endMs\":2000},\"score\":0.8}]}}");
            } else {
                respond(exchange, 500, "unexpected request");
            }
        });
        server.start();
        try {
            QdrantVectorStore store = new QdrantVectorStore(true,
                    "http://127.0.0.1:" + server.getAddress().getPort(), "", "video_chunks");
            List<QdrantVectorStore.VectorHit> hits = store.search(BINDING, List.of(0.1, 0.2), 3);
            assertEquals(1, hits.size(), "回包中的错源 payload 不能被信任");

            JSONObject body = JSON.parseObject(queryBody.get());
            JSONArray conditions = body.getJSONObject("filter").getJSONArray("must");
            assertEquals(4, conditions.size());
            assertTrue(queryBody.get().contains("fingerprint"));
            assertTrue(queryBody.get().contains("derivationVersion"));
            assertTrue(queryBody.get().contains("generation"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsMixedDimensionBatchBeforeAnyWrite() {
        QdrantVectorStore store = new QdrantVectorStore(true,
                "http://127.0.0.1:1", "", "video_chunks");
        VideoChunk first = new VideoChunk(0, 1_000, "first", List.of(), List.of(),
                List.of(0.1, 0.2));
        VideoChunk second = new VideoChunk(1_000, 2_000, "second", List.of(), List.of(),
                List.of(0.1));
        assertThrows(IllegalArgumentException.class,
                () -> store.upsert(BINDING, List.of(first, second)));
    }

    @Test
    void rejectsPartiallyVectorizedBatchInsteadOfPublishingIt() {
        QdrantVectorStore store = new QdrantVectorStore(true,
                "http://127.0.0.1:1", "", "video_chunks");
        VideoChunk ready = new VideoChunk(0, 1_000, "ready", List.of(), List.of(),
                List.of(0.1, 0.2));
        VideoChunk missing = new VideoChunk(1_000, 2_000, "missing", List.of(), List.of(), List.of());
        assertThrows(IllegalArgumentException.class,
                () -> store.upsert(BINDING, List.of(ready, missing)));
    }

    @Test
    void disabledStoreNeverReportsRemoteReadiness() {
        QdrantVectorStore store = new QdrantVectorStore(false,
                "http://127.0.0.1:1", "", "video_chunks");
        assertFalse(store.enabled());
        assertDoesNotThrow(() -> store.upsert(BINDING, List.of()));
        assertTrue(store.search(BINDING, List.of(0.1, 0.2), 3).isEmpty());
    }

    @Test
    void completenessReadsExactlyTheWrittenPointIdsWithoutVectorSearch() throws Exception {
        AtomicReference<List<String>> writtenIds = new AtomicReference<>();
        AtomicReference<String> retrievalBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String method = exchange.getRequestMethod();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (method.equals("GET")) {
                respond(exchange, 200,
                        "{\"result\":{\"config\":{\"params\":{\"vectors\":{\"size\":2}}}}}");
            } else if (method.equals("PUT")) {
                writtenIds.set(JSON.parseObject(body).getJSONArray("points").stream()
                        .map(value -> ((JSONObject) value).getString("id")).toList());
                respond(exchange, 200, "{\"status\":\"ok\"}");
            } else if (exchange.getRequestURI().getPath().endsWith("/points")) {
                retrievalBody.set(body);
                respond(exchange, 200, retrievalResponse(JSON.parseObject(body).getJSONArray("ids"), "complete"));
            } else {
                respond(exchange, 500, "unexpected request");
            }
        });
        server.start();
        try {
            QdrantVectorStore store = new QdrantVectorStore(true,
                    "http://127.0.0.1:" + server.getAddress().getPort(), "", "video_chunks");
            List<VideoChunk> chunks = List.of(
                    new VideoChunk(0, 1_000, "first", List.of(), List.of(), List.of(0.1, 0.2)),
                    new VideoChunk(1_000, 2_000, "second", List.of(), List.of(), List.of(0.2, 0.1)));
            store.upsert(BINDING, chunks);

            assertTrue(store.containsAll(BINDING, chunks));

            JSONObject request = JSON.parseObject(retrievalBody.get());
            assertEquals(writtenIds.get(), request.getJSONArray("ids").toJavaList(String.class));
            assertTrue(request.getBooleanValue("with_payload"));
            assertTrue(request.containsKey("with_vector"));
            assertFalse(request.getBooleanValue("with_vector"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void completenessRejectsMissingPointsAndEveryWrongBindingFieldWithoutCreatingCollection() throws Exception {
        for (String scenario : List.of("missing", "mediaId", "fingerprint", "derivationVersion", "generation", "id", "404", "503")) {
            AtomicInteger requests = new AtomicInteger();
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                requests.incrementAndGet();
                if (!exchange.getRequestMethod().equals("POST")
                        || !exchange.getRequestURI().getPath().endsWith("/points")) {
                    respond(exchange, 500, "unexpected collection or vector search request");
                    return;
                }
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                int status = scenario.equals("404") ? 404 : scenario.equals("503") ? 503 : 200;
                respond(exchange, status, retrievalResponse(JSON.parseObject(body).getJSONArray("ids"), scenario));
            });
            server.start();
            try {
                QdrantVectorStore store = new QdrantVectorStore(true,
                        "http://127.0.0.1:" + server.getAddress().getPort(), "", "video_chunks");
                List<VideoChunk> chunks = List.of(
                        new VideoChunk(0, 1_000, "first", List.of(), List.of(), List.of(0.1, 0.2)),
                        new VideoChunk(1_000, 2_000, "second", List.of(), List.of(), List.of(0.2, 0.1)));
                if (scenario.equals("503")) {
                    assertThrows(IllegalStateException.class, () -> store.containsAll(BINDING, chunks));
                } else {
                    assertFalse(store.containsAll(BINDING, chunks), scenario);
                }
                assertEquals(1, requests.get(), scenario);
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    void everyQdrantRequestHonorsTheRemainingStageDeadline() throws Exception {
        for (String blockedStage : List.of("lookup", "create", "query", "write", "delete", "contains")) {
            CountDownLatch release = new CountDownLatch(1);
            AtomicInteger blockedRequests = new AtomicInteger();
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                String method = exchange.getRequestMethod();
                String path = exchange.getRequestURI().getPath();
                exchange.getRequestBody().readAllBytes();
                boolean blocked = switch (blockedStage) {
                    case "lookup" -> method.equals("GET");
                    case "create" -> method.equals("PUT") && path.endsWith("/video_chunks");
                    case "query" -> path.endsWith("/query");
                    case "write" -> path.endsWith("/points");
                    case "delete" -> path.endsWith("/delete");
                    case "contains" -> method.equals("POST") && path.endsWith("/points");
                    default -> false;
                };
                if (blocked) {
                    blockedRequests.incrementAndGet();
                    try {
                        release.await(2, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    } finally {
                        exchange.close();
                    }
                    return;
                }
                if (method.equals("GET")) {
                    respond(exchange, blockedStage.equals("create") ? 404 : 200,
                            "{\"result\":{\"config\":{\"params\":{\"vectors\":{\"size\":2}}}}}");
                } else {
                    respond(exchange, 200, "{\"status\":\"ok\"}");
                }
            });
            server.start();
            try {
                QdrantVectorStore store = new QdrantVectorStore(true,
                        "http://127.0.0.1:" + server.getAddress().getPort(), "", "video_chunks");
                VideoChunk chunk = new VideoChunk(0, 1_000, "summary", List.of(), List.of(), List.of(0.1, 0.2));
                assertTimeout(Duration.ofMillis(750), () -> {
                    try (var ignored = AgentExecutionBudget.open(80)) {
                        assertThrows(AgentExecutionBudget.DeadlineExceededException.class, () -> {
                            if (blockedStage.equals("delete")) store.deleteGeneration(BINDING);
                            else if (blockedStage.equals("contains")) store.containsAll(BINDING, List.of(chunk));
                            else if (blockedStage.equals("lookup") || blockedStage.equals("query"))
                                store.search(BINDING, List.of(0.1, 0.2), 3);
                            else store.upsert(BINDING, List.of(chunk));
                        }, blockedStage);
                    }
                }, blockedStage);
                assertEquals(1, blockedRequests.get(), blockedStage);
            } finally {
                release.countDown();
                server.stop(0);
            }
        }
    }

    private static String retrievalResponse(JSONArray ids, String scenario) {
        JSONArray points = new JSONArray();
        for (int i = 0; i < ids.size(); i++) {
            if (scenario.equals("missing") && i == ids.size() - 1) continue;
            JSONObject payload = new JSONObject();
            payload.put("mediaId", BINDING.mediaId());
            payload.put("fingerprint", BINDING.fingerprint());
            payload.put("derivationVersion", BINDING.version());
            payload.put("generation", BINDING.generation());
            if (i == 0 && payload.containsKey(scenario)) {
                payload.put(scenario, scenario.equals("mediaId") ? 99L : "other");
            }
            JSONObject point = new JSONObject();
            point.put("id", scenario.equals("id") && i == 0 ? "unexpected-id" : ids.getString(i));
            point.put("payload", payload);
            points.add(point);
        }
        JSONObject response = new JSONObject();
        response.put("result", points);
        return response.toString();
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange,
                                int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
