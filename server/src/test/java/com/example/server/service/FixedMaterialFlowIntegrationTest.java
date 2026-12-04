package com.example.server.service;

import com.example.server.dto.FixedMediaMaterials;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.AgentCheckpointMapper;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.service.source.SourceIdentity;
import com.example.server.service.source.SourceSubtitleService;
import com.example.server.service.source.SubtitleCandidate;
import com.example.server.service.source.SubtitleOriginal;
import com.example.server.utils.AliyunAsrUtils;
import com.example.server.utils.MinioUtils;
import com.example.server.utils.OcrUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.PlatformTransactionManager;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * S4 真实依赖流验收。外部字幕、ASR 与 OCR 是计数替身；数据库、Redis、MinIO、FFmpeg 走本机真实服务。
 * 仅设置 S4_FIXED_MATERIAL_FLOW_INTEGRATION=true 时运行，避免普通单测隐式依赖开发环境。
 */
@SpringJUnitConfig(MediaLifecycleMysqlIntegrationTest.Config.class)
@EnabledIfEnvironmentVariable(named = "S4_FIXED_MATERIAL_FLOW_INTEGRATION", matches = "true")
class FixedMaterialFlowIntegrationTest {
    @TempDir Path directory;

    @org.springframework.beans.factory.annotation.Autowired MediaFileMapper media;
    @org.springframework.beans.factory.annotation.Autowired AgentCheckpointMapper checkpoints;
    @org.springframework.beans.factory.annotation.Autowired MediaLifecycleService lifecycle;
    @org.springframework.beans.factory.annotation.Autowired PlatformTransactionManager transactions;
    @org.springframework.beans.factory.annotation.Autowired JdbcTemplate jdbc;
    @org.springframework.beans.factory.annotation.Autowired ObjectMapper json;

    private final List<Long> fixtures = new ArrayList<>();
    private final List<ThreadPoolTaskExecutor> executors = new ArrayList<>();
    private final okhttp3.OkHttpClient http = new okhttp3.OkHttpClient.Builder().callTimeout(Duration.ofSeconds(30)).build();
    private MinioUtils objectStore;

    @AfterEach
    void cleanup() {
        try {
            for (Long id : fixtures) {
                MediaFile row = media.selectTombstone(id);
                if (row != null) {
                    for (var item : lifecycle.manifest(row).items) {
                        if ("OBJECT".equals(item.resource.kind())) objects().removeFile(item.resource.reference());
                    }
                    jdbc.update("DELETE FROM agent_checkpoints WHERE media_id=?", id);
                    jdbc.update("DELETE FROM media_files WHERE id=?", id);
                }
            }
        } finally {
            for (ThreadPoolTaskExecutor executor : executors) executor.shutdown();
            http.connectionPool().evictAll();
            http.dispatcher().executorService().shutdown();
        }
    }

    @Test
    void subtitleFirstFlowUsesRealMediaToolsAndRestartsFromPublishedSnapshot() throws Exception {
        pingRedis();
        Path video = fixtureVideo();
        Long id = fixture(video);
        SourceSubtitleService source = mock(SourceSubtitleService.class);
        AtomicInteger listCalls = new AtomicInteger();
        AtomicInteger fetchCalls = new AtomicInteger();
        SubtitleCandidate candidate = new SubtitleCandidate("manual-zh", "zh-CN", "MANUAL", "json",
                URI.create("https://subtitle.invalid/manual.json"));
        byte[] original = "{\"body\":[{\"from\":0.25,\"to\":2.375,\"content\":\" 原始字幕 \"}]}"
                .getBytes(StandardCharsets.UTF_8);
        when(source.list(any(), any(), any())).thenAnswer(invocation -> { listCalls.incrementAndGet(); return List.of(candidate); });
        when(source.fetch(eq(candidate), any())).thenAnswer(invocation -> { fetchCalls.incrementAndGet(); return new SubtitleOriginal(original, "json"); });

        AliyunAsrUtils asrProvider = mock(AliyunAsrUtils.class);
        OcrUtils ocr = mock(OcrUtils.class);
        when(ocr.recognize(any())).thenReturn("fixture OCR");
        VideoContextService builder = builder(source, asrProvider, ocr);
        FixedMaterialStore store = store();
        FixedMaterialStore.BuildClaim claim = claim(store, id, "subtitle flow");

        FixedMediaMaterials prepared = builder.prepare(id, video.toString(), "s4-real", claim.attemptId());
        assertEquals("SUBTITLE", prepared.text().kind());
        assertEquals(2375, prepared.text().observations().getFirst().endMs());
        assertEquals("fixture OCR", prepared.frames().getFirst().ocrText());
        verify(asrProvider, never()).audioToText(anyString());
        store.publish(claim, prepared);

        FixedMediaMaterials restored = store().read(id);
        assertEquals(prepared.fingerprint(), restored.fingerprint());
        assertEquals(prepared.context(), restored.context());
        assertArrayEquals(original, restored.text().original());
        assertEquals(1, listCalls.get());
        assertEquals(1, fetchCalls.get());
        verify(asrProvider, never()).audioToText(anyString());
    }

    @Test
    void noSubtitleFlowUsesMeasuredTailForAsrAndDoesNotCallProviderAfterRestart() throws Exception {
        pingRedis();
        Path video = fixtureVideo();
        Long id = fixture(video);
        SourceSubtitleService source = mock(SourceSubtitleService.class);
        when(source.list(any(), any(), any())).thenReturn(List.of());
        AliyunAsrUtils asrProvider = mock(AliyunAsrUtils.class);
        when(asrProvider.audioToText(anyString())).thenReturn("asr fixture");
        VideoContextService builder = builder(source, asrProvider, mock(OcrUtils.class));
        FixedMaterialStore store = store();
        FixedMaterialStore.BuildClaim claim = claim(store, id, "asr flow");

        FixedMediaMaterials prepared = builder.prepare(id, video.toString(), "s4-real", claim.attemptId());
        assertEquals("ASR", prepared.text().kind());
        assertEquals("FRAGMENT", prepared.text().precision());
        assertTrue(prepared.text().observations().stream().anyMatch(item -> item.endMs() == 2375));
        verify(asrProvider, times(1)).audioToText(anyString());
        store.publish(claim, prepared);
        FixedMediaMaterials restored = store().read(id);
        assertEquals(prepared.fingerprint(), restored.fingerprint());
        assertEquals("asr fixture", restored.context().transcriptText());
        verify(asrProvider, times(1)).audioToText(anyString());
    }

    private VideoContextService builder(SourceSubtitleService source, AliyunAsrUtils asrProvider, OcrUtils ocr) {
        ThreadPoolTaskExecutor asrExecutor = executor();
        ThreadPoolTaskExecutor ocrExecutor = executor();
        return new VideoContextService(new SegmentedTranscriptionService(asrProvider, mock(AgentTelemetry.class)), ocr,
                objects(), asrExecutor, ocrExecutor, mock(AgentTelemetry.class), lifecycle,
                new SubtitleSelectionService(source, json), json);
    }

    private ThreadPoolTaskExecutor executor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(2);
        executor.initialize();
        executors.add(executor);
        return executor;
    }

    private FixedMaterialStore store() {
        return new FixedMaterialStore(media, checkpoints, lifecycle, objects(), json, transactions);
    }

    private FixedMaterialStore.BuildClaim claim(FixedMaterialStore store, Long id, String goal) {
        String admission = store.admit(id, goal, com.example.server.dto.AnalysisMode.GENERAL);
        return store.claimBuild(store.claimExecution(id, goal, com.example.server.dto.AnalysisMode.GENERAL, admission));
    }

    private Long fixture(Path video) throws Exception {
        MediaFile row = new MediaFile();
        row.setUserId(9000017L);
        row.setFilename("s4-real-material.mp4");
        row.setStatus("COMPLETED");
        row.setFilePath(video.toString());
        row.setSourceType("YOUTUBE");
        row.setSourceIdentity(json.writeValueAsString(new SourceIdentity("YOUTUBE",
                "https://www.youtube.com/watch?v=ABCDEFGHIJK", "YOUTUBE", "ABCDEFGHIJK", null,
                "ABCDEFGHIJK", null, null, null, false)));
        row.setUploadTime(LocalDateTime.now());
        assertEquals(1, media.insert(row));
        fixtures.add(row.getId());
        return row.getId();
    }

    private Path fixtureVideo() throws Exception {
        Path video = directory.resolve("s4-real.mkv");
        Process process = new ProcessBuilder("ffmpeg", "-y", "-f", "lavfi", "-i",
                "testsrc2=size=160x90:rate=10", "-f", "lavfi", "-i",
                "sine=frequency=440:sample_rate=16000", "-t", "2.375", "-c:v", "ffv1",
                "-c:a", "pcm_s16le", video.toString()).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertTrue(process.waitFor(60, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(0, process.exitValue());
        return video;
    }

    private void pingRedis() {
        String host = System.getenv().getOrDefault("REDIS_HOST", "127.0.0.1");
        int port = Integer.parseInt(System.getenv().getOrDefault("REDIS_PORT", "6379"));
        RedisStandaloneConfiguration configuration = new RedisStandaloneConfiguration(host, port);
        String password = System.getenv("REDIS_PASSWORD");
        if (password != null && !password.isBlank() && !password.startsWith("change-"))
            configuration.setPassword(RedisPassword.of(password));
        LettuceConnectionFactory factory = new LettuceConnectionFactory(configuration);
        factory.afterPropertiesSet();
        try (var connection = factory.getConnection()) { assertEquals("PONG", connection.ping()); }
        finally { factory.destroy(); }
    }

    private MinioUtils objects() {
        if (objectStore != null) return objectStore;
        String endpoint = System.getenv().getOrDefault("MINIO_ENDPOINT", "http://127.0.0.1:9000");
        String access = java.util.Objects.requireNonNull(System.getenv("MINIO_ACCESS_KEY"));
        String secret = java.util.Objects.requireNonNull(System.getenv("MINIO_SECRET_KEY"));
        String bucket = System.getenv().getOrDefault("MINIO_BUCKET", "media");
        io.minio.MinioClient client = io.minio.MinioClient.builder().endpoint(endpoint)
                .credentials(access, secret).httpClient(http).build();
        objectStore = new MinioUtils(client, client, bucket, endpoint);
        return objectStore;
    }
}
