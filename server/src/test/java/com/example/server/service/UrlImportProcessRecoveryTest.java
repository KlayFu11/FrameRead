package com.example.server.service;

import com.example.server.config.SourceProperties;
import com.example.server.config.UrlImportProperties;
import com.example.server.entity.MediaFile;
import com.example.server.exception.BusinessException;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.service.source.BoundedSourceExecutor;
import com.example.server.service.source.DownloadedSource;
import com.example.server.service.source.ResolvedSource;
import com.example.server.service.source.SourceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 真实 JVM 被强制终止后核对持久化恢复；业务状态通过明确故障注入设置，不冒充平台下载。 */
@EnabledIfEnvironmentVariable(named = "S3_MYSQL_INTEGRATION", matches = "true")
public class UrlImportProcessRecoveryTest {
    private static final long USER = 9000041L;
    private static final byte[] PAYLOAD = {11, 22, 33, 44, 55};
    private static final String ENDPOINT = System.getenv().getOrDefault("MINIO_ENDPOINT", "http://127.0.0.1:9000");
    @TempDir Path temporary;
    private final String host = "s3-process-" + UUID.randomUUID();
    private final List<Process> processes = new ArrayList<>();

    @AfterEach void cleanup() throws Exception {
        for (Process process : processes) stop(process);
        try (var fixture = new Fixture(temporary, host)) {
            for (String id : fixture.jdbc.queryForList(
                    "SELECT id FROM url_import_preparations WHERE host_id=?", String.class, host)) {
                var row = fixture.store.read(id);
                fixture.client.removeObject(RemoveObjectArgs.builder().bucket(bucket()).object(row.objectKey).build());
                if (row.mediaId != null) fixture.jdbc.update("DELETE FROM media_files WHERE id=?", row.mediaId);
                fixture.jdbc.update("DELETE FROM url_import_preparations WHERE id=?", id);
            }
        }
    }

    @Test void livingOwnerBlocksCleanupAndKilledOwnerIsReconciledByAnotherJvm() throws Exception {
        Process owner = launch("prepare-tree", "");
        String id = awaitReady(owner, "prepare-tree");
        try (var fixture = new Fixture(temporary, host)) {
            var before = fixture.store.read(id);
            assertEquals(owner.pid(), before.ledger.ownerPid);
            ProcessIdentity.forPid(owner.pid()).ifPresent(identity -> {
                assertEquals(identity.bootId(), before.ledger.ownerBootId);
                assertEquals(identity.startTicks(), before.ledger.ownerStartTicks);
            });
            assertFalse(before.ledger.treeStopped);
            assertTrue(Files.exists(fixture.store.directory(before).resolve("partial.bin")));
            fixture.cleanup.cleanupNow(id);
            var alive = fixture.store.read(id);
            assertEquals("PHYSICAL_EXECUTION_UNSETTLED", alive.ledger.localReason,
                    "state=" + alive.state + ", deadline=" + alive.deadline + ", now=" + System.currentTimeMillis()
                            + ", localNext=" + alive.ledger.localNext + ", claimUntil=" + alive.ledger.claimUntil);
            assertFalse(alive.ledger.localDone);
            assertNotNull(alive.slot);
            assertThrows(BusinessException.class, () -> fixture.store.begin(USER));
            stop(owner);
            fixture.store.locked(id, row -> { row.ledger.localNext = 0; return null; });
            runRecovery("recover", id);
            var recovered = fixture.store.read(id);
            assertEquals("CLOSED", recovered.state);
            assertEquals("DONE", recovered.cleanupStatus);
            assertTrue(recovered.ledger.treeStopped);
            assertEquals(2, recovered.ledger.localAttempts);
            assertNull(recovered.slot);
            assertNull(recovered.mediaId);
            assertFalse(Files.exists(fixture.store.directory(recovered)));
            var replacement = fixture.store.begin(USER);
            fixture.store.close(replacement.id);
        }
    }

    @Test void unknownObjectAndCleanupBudgetSurviveTwoRecoveryJvmsWithoutReleasingResponsibility() throws Exception {
        Process owner = launch("prepare-unknown", "");
        String id = awaitReady(owner, "prepare-unknown");
        stop(owner);
        runRecovery("recover-four", id);
        try (var fixture = new Fixture(temporary, host)) {
            var four = fixture.store.read(id);
            assertEquals(4, four.ledger.objectAttempts);
            assertEquals("UNKNOWN", four.ledger.objectState);
            assertNotNull(four.slot);
            assertObject(fixture, four.objectKey);
            runRecovery("recover-fifth", id);
            var exhausted = fixture.store.read(id);
            assertEquals("EXHAUSTED", exhausted.cleanupStatus);
            assertEquals(5, exhausted.ledger.objectAttempts);
            assertFalse(exhausted.ledger.objectDone);
            assertEquals("OBJECT_WRITE_UNSETTLED", exhausted.ledger.objectReason);
            assertNotNull(exhausted.slot);
            assertNull(exhausted.mediaId);
            assertThrows(BusinessException.class, () -> fixture.store.begin(USER));
            assertObject(fixture, exhausted.objectKey);
        }
    }

    @Test void adoptedObjectAndPublicationBindingSurviveOwnerDeathAndRecoveryJvm() throws Exception {
        Process owner = launch("prepare-published", "");
        String id = awaitReady(owner, "prepare-published");
        stop(owner);
        try (var fixture = new Fixture(temporary, host)) {
            Long mediaId = fixture.store.read(id).mediaId;
            assertNotNull(mediaId);
            runRecovery("recover", id);
            var recovered = fixture.store.read(id);
            assertEquals("PUBLISHED", recovered.state);
            assertEquals(mediaId, recovered.mediaId);
            assertEquals("ADOPTED", recovered.ledger.objectState);
            assertEquals("DONE", recovered.cleanupStatus);
            assertEquals(0, recovered.ledger.objectAttempts);
            assertFalse(Files.exists(fixture.store.directory(recovered)));
            assertEquals(1, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM media_files WHERE id=? AND deleted=0",
                    Integer.class, mediaId));
            assertObject(fixture, recovered.objectKey);
        }
    }

    @Test void deletedPublishedMediaRemainsDeletedAndRecoveryNeverPublishesAReplacement() throws Exception {
        Process owner = launch("prepare-published", "");
        String id = awaitReady(owner, "prepare-published");
        try (var fixture = new Fixture(temporary, host)) {
            var published = fixture.store.read(id);
            Long originalMediaId = published.mediaId;
            assertNotNull(originalMediaId);
            var lifecycle = fixture.context.getBean(MediaLifecycleService.class);
            assertEquals(originalMediaId, lifecycle.requireOwned(originalMediaId, USER).getId());
            int mediaCount = fixture.jdbc.queryForObject("SELECT COUNT(*) FROM media_files WHERE user_id=?",
                    Integer.class, USER);
            lifecycle.markDeleted(originalMediaId, USER, List.of(), () -> {});
            assertThrows(NoSuchElementException.class, () -> lifecycle.requireOwned(originalMediaId, USER));
            stop(owner);

            runRecovery("recover", id);

            var recovered = fixture.store.read(id);
            assertEquals("PUBLISHED", recovered.state);
            assertEquals(originalMediaId, recovered.mediaId);
            assertEquals("ADOPTED", recovered.ledger.objectState);
            assertEquals("DONE", recovered.cleanupStatus);
            assertEquals(0, recovered.ledger.objectAttempts);
            assertNull(recovered.slot);
            assertFalse(Files.exists(fixture.store.directory(recovered)));
            assertThrows(NoSuchElementException.class, () -> lifecycle.requireOwned(originalMediaId, USER));
            assertEquals(1, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM media_files WHERE id=? AND deleted=1",
                    Integer.class, originalMediaId));
            assertEquals(mediaCount, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM media_files WHERE user_id=?",
                    Integer.class, USER));
            assertEquals(0, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM media_files WHERE user_id=? AND deleted=0",
                    Integer.class, USER));
            assertEquals(1, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM url_import_preparations WHERE host_id=?",
                    Integer.class, host));
            assertObject(fixture, recovered.objectKey);
        }
    }

    private static void assertObject(Fixture fixture, String key) throws Exception {
        try (var input = fixture.client.getObject(GetObjectArgs.builder().bucket(bucket()).object(key).build())) {
            assertArrayEquals(PAYLOAD, input.readAllBytes());
        }
    }

    private Process launch(String mode, String id) throws Exception {
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        String arguments = "-cp\n\"" + classpath.replace('\\', '/') + "\"\n" +
                UrlImportProcessRecoveryTest.class.getName() + "\n" + mode + "\n\"" +
                temporary.toString().replace('\\', '/') + "\"\n" + host + "\n" + (id.isEmpty() ? "none" : id) + "\n";
        Path argumentFile = temporary.resolve(mode + ".args");
        Files.writeString(argumentFile, arguments);
        Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "@" + argumentFile).redirectErrorStream(true)
                .redirectOutput(temporary.resolve(mode + ".log").toFile()).start();
        processes.add(process);
        return process;
    }

    private String awaitReady(Process process, String mode) throws Exception {
        Path ready = temporary.resolve(mode + ".ready");
        long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
        while (!Files.exists(ready) && process.isAlive() && System.nanoTime() < deadline) Thread.sleep(50);
        Path log = temporary.resolve(mode + ".log");
        if (!Files.exists(ready) && Files.exists(log)) {
            // JUnit 会回收临时目录；失败诊断必须在回收后仍可核查。
            Path retained = Path.of("target", "process-recovery-failures", temporary.getFileName().toString());
            Files.createDirectories(retained);
            log = Files.copy(log, retained.resolve(mode + ".log"));
        }
        assertTrue(Files.exists(ready), "Child did not become ready; inspect " + log);
        return Files.readString(ready).strip();
    }

    private void runRecovery(String mode, String id) throws Exception {
        Process recovery = launch(mode, id);
        assertTrue(recovery.waitFor(45, TimeUnit.SECONDS), "Recovery JVM timed out");
        assertEquals(0, recovery.exitValue(), "Recovery JVM failed; inspect " + temporary.resolve(mode + ".log"));
        assertEquals(id, Files.readString(temporary.resolve(mode + ".ready")).strip());
    }

    private static void stop(Process process) throws Exception {
        if (process.isAlive()) {
            process.destroyForcibly();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "Owned test JVM did not exit");
        }
    }

    private static String bucket() { return System.getenv().getOrDefault("MINIO_BUCKET", "media"); }

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        Path directory = Path.of(args[1]);
        try (var fixture = new Fixture(directory, args[2])) {
            String id;
            if (mode.startsWith("prepare-")) {
                var row = fixture.store.begin(USER);
                id = row.id;
                Files.createDirectories(fixture.store.directory(row));
                Files.write(fixture.store.directory(row).resolve("partial.bin"), PAYLOAD);
                if (mode.equals("prepare-tree")) {
                    fixture.store.fetchStarted(id);
                    // 明确构造过期夹具，避免跨 JVM 墙钟微小回拨让 1ms 截止重新变成未来。
                    fixture.jdbc.update("UPDATE url_import_preparations SET deadline=? WHERE id=?", 0L, id);
                } else {
                    fixture.store.objectStarted(id);
                    fixture.client.putObject(PutObjectArgs.builder().bucket(bucket()).object(row.objectKey)
                            .stream(new ByteArrayInputStream(PAYLOAD), PAYLOAD.length, -1).build());
                    if (mode.equals("prepare-unknown")) {
                        // 故障注入：远端已有字节，但客户端未收到可用于结算的成功回执。
                        fixture.store.objectUnknown(id);
                        fixture.store.close(id);
                    } else if (mode.equals("prepare-published")) {
                        fixture.store.objectSettled(id);
                        MediaFile media = new MediaFile();
                        media.setFilename("process-recovery.mp4");
                        media.setFilePath(ENDPOINT + "/" + bucket() + "/" + row.objectKey);
                        media.setSourceType("GENERIC");
                        media.setSourceIdentity("{\"canonicalUrl\":\"https://example.com/recovery\"}");
                        media.setSourceSha256(java.util.HexFormat.of().formatHex(
                                java.security.MessageDigest.getInstance("SHA-256").digest(PAYLOAD)));
                        fixture.store.publish(id, media);
                    } else throw new IllegalArgumentException("Unknown preparation mode");
                }
                Files.writeString(directory.resolve(mode + ".ready"), id);
                Thread.sleep(Duration.ofMinutes(2));
            } else {
                id = args[3];
                int attempts = mode.equals("recover-four") ? 4 : 1;
                for (int count = 0; count < attempts; count++) {
                    fixture.store.locked(id, row -> {
                        row.ledger.localNext = 0;
                        row.ledger.objectNext = 0;
                        return null;
                    });
                    fixture.cleanup.cleanupNow(id);
                }
                Files.writeString(directory.resolve(mode + ".ready"), id);
            }
        }
    }

    private static class Fixture implements AutoCloseable {
        final AnnotationConfigApplicationContext context =
                new AnnotationConfigApplicationContext(UrlImportMysqlIntegrationTest.Config.class);
        final JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
        final MinioClient client = MinioClient.builder().endpoint(ENDPOINT)
                .credentials(System.getenv("MINIO_ACCESS_KEY"), System.getenv("MINIO_SECRET_KEY")).build();
        final UrlImportStore store;
        final UrlImportObjectStore objects;
        final UrlImportCleanupService cleanup;

        Fixture(Path directory, String host) {
            var properties = new UrlImportProperties();
            properties.setHostId(host);
            properties.setDirectory(directory.resolve("imports").toString());
            store = new UrlImportStore(jdbc, context.getBean(PlatformTransactionManager.class),
                    context.getBean(ObjectMapper.class), context.getBean(MediaFileMapper.class), properties);
            objects = new UrlImportObjectStore(client, client, bucket(), ENDPOINT);
            var sourceProperties = new SourceProperties();
            var source = new SourceService(sourceProperties, (uri, deadline) -> {
                throw new AssertionError("Recovery must never perform network resolution");
            }, new BoundedSourceExecutor(sourceProperties)) {
                @Override public ResolvedSource resolve(String input, Path directory, Instant deadline) {
                    throw new AssertionError("Recovery must never resolve a source again");
                }

                @Override public DownloadedSource download(ResolvedSource source, Path directory, Instant deadline) {
                    throw new AssertionError("Recovery must never download or resume business work");
                }
            };
            cleanup = new UrlImportCleanupService(store, objects, source, properties);
        }

        @Override public void close() { objects.close(); context.close(); }
    }
}
