package com.example.server.service;

import com.example.server.dto.MediaCleanupResource;
import com.example.server.dto.VideoChunk;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.AgentCheckpointMapper;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.utils.MinioUtils;
import io.minio.MinioClient;
import io.minio.StatObjectArgs;
import io.minio.errors.ErrorResponseException;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.PlatformTransactionManager;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 使用真实 MySQL、MinIO 与独占 Qdrant collection 验证晚到资源回收，不调用模型。 */
@SpringJUnitConfig(MediaLifecycleMysqlIntegrationTest.Config.class)
@EnabledIfEnvironmentVariable(named = "S1_MYSQL_INTEGRATION", matches = "true")
class MediaResourceMysqlIntegrationTest {
    @Autowired MediaLifecycleService lifecycle;
    @Autowired MediaFileMapper media;
    @Autowired AgentCheckpointMapper checkpoints;
    @Autowired PlatformTransactionManager transactions;
    @Autowired JdbcTemplate jdbc;
    private final List<Long> fixtures = new ArrayList<>();

    @AfterEach
    void removeOnlyTestMediaRows() {
        for (Long id : fixtures) {
            jdbc.update("DELETE FROM agent_checkpoints WHERE media_id=?", id);
            jdbc.update("DELETE FROM media_files WHERE id=?", id);
        }
    }

    @Test
    void realLateObjectAndVectorWritesAreReclaimedWithoutTouchingAnotherMedia() throws Exception {
        String endpoint = System.getenv().getOrDefault("MINIO_ENDPOINT", "http://127.0.0.1:9000");
        String qdrantUrl = System.getenv().getOrDefault("QDRANT_URL", "http://127.0.0.1:6333");
        String bucket = System.getenv().getOrDefault("MINIO_BUCKET", "media");
        String qdrantKey = System.getenv().getOrDefault("QDRANT_API_KEY", "");
        String collection = "s1_resource_test_" + UUID.randomUUID().toString().replace("-", "");
        OkHttpClient http = new OkHttpClient.Builder().callTimeout(Duration.ofSeconds(30)).build();
        MinioClient client = MinioClient.builder().endpoint(endpoint)
                .credentials(required("MINIO_ACCESS_KEY"), required("MINIO_SECRET_KEY"))
                .httpClient(http).build();
        MinioUtils objects = new MinioUtils(client, client, bucket, endpoint);
        QdrantVectorStore vectors = new QdrantVectorStore(true, qdrantUrl, qdrantKey, collection);
        Long deleted = fixture();
        Long other = fixture();
        String deletedObject = "media/" + deleted + "/evidence-frames/s1-" + UUID.randomUUID() + ".jpg";
        String otherObject = "media/" + other + "/evidence-frames/s1-" + UUID.randomUUID() + ".jpg";
        Path input = Files.createTempFile("s1-resource-", ".jpg");
        CountDownLatch prepared = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> writer = null;
        try {
            Files.write(input, new byte[]{1, 2, 3, 4});
            objects.uploadLocalObject(input.toFile(), otherObject);
            vectors.upsert(other, chunks());
            assertTrue(exists(client, bucket, otherObject));
            assertFalse(vectors.search(other, List.of(1.0, 0.0, 0.0), 10).isEmpty());

            String objectToken = lifecycle.reserveResource(deleted,
                    new MediaCleanupResource("OBJECT", objects.objectUrl(deletedObject)), Duration.ofSeconds(120));
            String vectorToken = lifecycle.reserveResource(deleted,
                    new MediaCleanupResource("VECTOR", deleted.toString()), Duration.ofSeconds(120));
            writer = CompletableFuture.runAsync(() -> {
                prepared.countDown();
                try {
                    if (!release.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("资源写入屏障超时");
                    objects.uploadLocalObject(input.toFile(), deletedObject);
                    vectors.upsert(deleted, chunks());
                } catch (Exception e) {
                    throw new IllegalStateException("真实资源写入失败", e);
                } finally {
                    lifecycle.settleResource(deleted, objectToken);
                    lifecycle.settleResource(deleted, vectorToken);
                }
            });
            assertTrue(prepared.await(5, TimeUnit.SECONDS));
            lifecycle.markDeleted(deleted, 9000002L, List.of(), () -> checkpoints.deleteByMediaId(deleted));
            MediaCleanupService cleanup = new MediaCleanupService(media, lifecycle, transactions,
                    List.of(new ObjectMediaCleanupHandler(objects), new VectorMediaCleanupHandler(vectors)), 5, 1);
            cleanup.cleanupNow(deleted);
            assertEquals("PENDING", media.selectTombstone(deleted).getCleanupStatus());
            assertTrue(lifecycle.manifest(media.selectTombstone(deleted)).items.stream()
                    .allMatch(item -> !item.done && item.attempts == 0));
            assertFalse(lifecycle.isActive(deleted));

            release.countDown();
            writer.get(90, TimeUnit.SECONDS);
            assertTrue(exists(client, bucket, deletedObject), "确认真实晚到 PUT 已完成");
            assertFalse(vectors.search(deleted, List.of(1.0, 0.0, 0.0), 10).isEmpty(), "确认真实晚到 upsert 已完成");
            cleanup.cleanupNow(deleted);

            assertEquals("DONE", media.selectTombstone(deleted).getCleanupStatus());
            assertFalse(exists(client, bucket, deletedObject));
            assertTrue(vectors.search(deleted, List.of(1.0, 0.0, 0.0), 10).isEmpty());
            assertTrue(exists(client, bucket, otherObject));
            assertFalse(vectors.search(other, List.of(1.0, 0.0, 0.0), 10).isEmpty());
            assertTrue(lifecycle.isActive(other));
        } finally {
            release.countDown();
            try {
                if (writer != null) writer.get(90, TimeUnit.SECONDS);
            } finally {
                try {
                    try {
                        objects.removeObject(deletedObject);
                    } finally {
                        objects.removeObject(otherObject);
                    }
                } finally {
                    try {
                        Request.Builder request = new Request.Builder()
                                .url(qdrantUrl + "/collections/" + collection).delete();
                        if (!qdrantKey.isBlank()) request.header("api-key", qdrantKey);
                        try (Response response = http.newCall(request.build()).execute()) {
                            assertTrue(response.isSuccessful() || response.code() == 404,
                                    "仅移除本测试独占 collection");
                        }
                    } finally {
                        Files.deleteIfExists(input);
                        http.connectionPool().evictAll();
                        http.dispatcher().executorService().shutdown();
                    }
                }
            }
        }
    }

    private Long fixture() {
        MediaFile row = new MediaFile();
        row.setUserId(9000002L);
        row.setFilename("s1-resource-integration.mp4");
        row.setStatus("COMPLETED");
        row.setFilePath("test://s1-resource-fixture");
        row.setUploadTime(LocalDateTime.now());
        assertEquals(1, media.insert(row));
        fixtures.add(row.getId());
        return row.getId();
    }

    private static List<VideoChunk> chunks() {
        return List.of(new VideoChunk(0, 1000, "synthetic integration vector", List.of(), List.of(), List.of(1.0, 0.0, 0.0)));
    }

    private static boolean exists(MinioClient client, String bucket, String object) throws Exception {
        try {
            client.statObject(StatObjectArgs.builder().bucket(bucket).object(object).build());
            return true;
        } catch (ErrorResponseException e) {
            if ("NoSuchKey".equals(e.errorResponse().code()) || "NoSuchObject".equals(e.errorResponse().code())) return false;
            throw e;
        }
    }

    private static String required(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + key);
        return value;
    }
}
