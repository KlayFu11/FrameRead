package com.example.server.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.example.server.dto.MediaCleanupResource;
import com.example.server.dto.TaskStage;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.AgentCheckpointMapper;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.repository.AgentCheckpointRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.session.SqlSessionFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** 仅创建和移除本测试的媒体，验证真实 InnoDB 行锁与持久清理。 */
@SpringJUnitConfig(MediaLifecycleMysqlIntegrationTest.Config.class)
@EnabledIfEnvironmentVariable(named = "S1_MYSQL_INTEGRATION", matches = "true")
class MediaLifecycleMysqlIntegrationTest {
    @Autowired MediaLifecycleService lifecycle;
    @Autowired MediaFileMapper media;
    @Autowired AgentCheckpointMapper checkpoints;
    @Autowired AgentCheckpointRepository repository;
    @Autowired AgentCheckpointService checkpointService;
    @Autowired PlatformTransactionManager transactions;
    @Autowired JdbcTemplate jdbc;
    private final List<Long> fixtures = new ArrayList<>();

    @AfterEach
    void removeOnlyTestFixtures() {
        for (Long id : fixtures) {
            jdbc.update("DELETE FROM agent_checkpoints WHERE media_id=?", id);
            jdbc.update("DELETE FROM media_files WHERE id=?", id);
        }
    }

    @Test
    void completedWriteThenDeleteRemovesAllDurableBusinessData() {
        Long id = fixture();
        writeAll(id);
        assertEquals("checkpoint", repository.read(id, "s1-test", "s1:test:" + id, "result", String.class));
        delete(id, List.of());
        assertDeletedWithoutBusinessData(id);
        assertThrows(NoSuchElementException.class, () -> writeAll(id));
        assertNull(repository.read(id, "s1-test", "s1:test:" + id, "result", String.class));
        assertThrows(NoSuchElementException.class, () -> lifecycle.requireOwned(id, 9000001L));
    }

    @Test
    void deleteWaitsForWritingTransactionAndThenErasesItsResult() throws Exception {
        Long id = fixture();
        CountDownLatch writerLocked = new CountDownLatch(1);
        CountDownLatch releaseWriter = new CountDownLatch(1);
        CompletableFuture<Void> writer = CompletableFuture.runAsync(() -> lifecycle.withActiveMedia(id, () -> {
            writerLocked.countDown();
            await(releaseWriter);
            writeAll(id);
            return null;
        }));
        assertTrue(writerLocked.await(5, TimeUnit.SECONDS));
        CountDownLatch deleteStarted = new CountDownLatch(1);
        CompletableFuture<Void> deletion = CompletableFuture.runAsync(() -> {
            deleteStarted.countDown();
            delete(id, List.of());
        });
        try {
            assertTrue(deleteStarted.await(5, TimeUnit.SECONDS));
            assertThrows(java.util.concurrent.TimeoutException.class, () -> deletion.get(150, TimeUnit.MILLISECONDS));
        } finally {
            releaseWriter.countDown();
        }
        writer.get(5, TimeUnit.SECONDS);
        deletion.get(5, TimeUnit.SECONDS);
        assertDeletedWithoutBusinessData(id);
    }

    @Test
    void waitingWriterRechecksDeletedRowAfterDeleteCommits() throws Exception {
        Long id = fixture();
        CountDownLatch deleteLocked = new CountDownLatch(1);
        CountDownLatch releaseDelete = new CountDownLatch(1);
        CompletableFuture<Void> deletion = CompletableFuture.runAsync(() ->
                lifecycle.markDeleted(id, 9000001L, List.of(), () -> {
                    deleteLocked.countDown();
                    await(releaseDelete);
                    checkpoints.deleteByMediaId(id);
                }));
        assertTrue(deleteLocked.await(5, TimeUnit.SECONDS));
        CompletableFuture<Void> writer = CompletableFuture.runAsync(() -> writeAll(id));
        try {
            assertThrows(java.util.concurrent.TimeoutException.class, () -> writer.get(150, TimeUnit.MILLISECONDS));
        } finally {
            releaseDelete.countDown();
        }
        deletion.get(5, TimeUnit.SECONDS);
        var failed = assertThrows(java.util.concurrent.ExecutionException.class, () -> writer.get(5, TimeUnit.SECONDS));
        assertInstanceOf(NoSuchElementException.class, failed.getCause());
        assertDeletedWithoutBusinessData(id);
    }

    @Test
    void cleanupWaitsForReservedExternalWriteAndSurvivesNewWorkerInstance() {
        Long id = fixture();
        String token = lifecycle.reserveResource(id, new MediaCleanupResource("TEST", "late-object"), Duration.ofMinutes(2));
        delete(id, List.of());
        AtomicInteger calls = new AtomicInteger();
        MediaCleanupHandler handler = handler(() -> calls.incrementAndGet());
        worker(handler).cleanupNow(id);
        assertEquals(0, calls.get(), "尚在写入保护期内不能完成清理");
        lifecycle.settleResource(id, token);
        worker(handler).cleanupNow(id);
        assertEquals(1, calls.get());
        assertEquals("DONE", media.selectTombstone(id).getCleanupStatus());
        assertFalse(lifecycle.isActive(id));
    }

    @Test
    void afterCommitReservationIsDurableAndLateRealRedisWriteIsReclaimed() throws Exception {
        Long id = fixture();
        Long other = fixture();
        var configuration = new RedisStandaloneConfiguration(
                System.getenv().getOrDefault("REDIS_HOST", "127.0.0.1"),
                Integer.parseInt(System.getenv().getOrDefault("REDIS_PORT", "6379")));
        configuration.setDatabase(Integer.parseInt(System.getenv().getOrDefault("REDIS_DATABASE", "0")));
        String password = System.getenv("REDIS_PASSWORD");
        if (password != null && !password.isBlank()) configuration.setPassword(password);
        var client = LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(3)).build();
        var connection = new LettuceConnectionFactory(configuration, client);
        connection.afterPropertiesSet();
        connection.start();
        var redis = new StringRedisTemplate(connection);
        String key = "agent:checkpoint:" + id + ":late";
        String otherKey = "agent:checkpoint:" + other + ":late";
        CountDownLatch projectionStarted = new CountDownLatch(1);
        CountDownLatch releaseProjection = new CountDownLatch(1);
        CompletableFuture<Void> writer = null;
        try {
            redis.opsForValue().set(otherKey, "other-media");
            writer = CompletableFuture.runAsync(() -> lifecycle.withActiveMedia(id, () -> {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        lifecycle.writeRuntimeProjection(id, () -> {
                            projectionStarted.countDown();
                            await(releaseProjection);
                            redis.opsForValue().set(key, "late-private-result");
                        });
                    }
                });
                return null;
            }));
            assertTrue(projectionStarted.await(5, TimeUnit.SECONDS));
            // 此读取使用独立连接，证明 afterCommit 中的 REQUIRES_NEW 已真正提交。
            var persisted = lifecycle.manifest(media.selectTombstone(id));
            assertTrue(persisted.items.stream().anyMatch(item ->
                    "RUNTIME_REDIS".equals(item.resource.kind()) && !item.settled));
            delete(id, List.of());
            var handler = new MediaRuntimeCleanupHandler(redis, mock(AgentTelemetry.class));
            var worker = new MediaCleanupService(media, lifecycle, transactions, List.of(handler), 2, 1);
            worker.cleanupNow(id);
            assertEquals("PENDING", media.selectTombstone(id).getCleanupStatus());
            releaseProjection.countDown();
            writer.get(5, TimeUnit.SECONDS);
            assertEquals("late-private-result", redis.opsForValue().get(key));
            worker.cleanupNow(id);
            assertNull(redis.opsForValue().get(key));
            assertEquals("other-media", redis.opsForValue().get(otherKey));
            assertEquals("DONE", media.selectTombstone(id).getCleanupStatus());
            assertDeletedWithoutBusinessData(id);
        } finally {
            releaseProjection.countDown();
            if (writer != null) writer.get(5, TimeUnit.SECONDS);
            redis.delete(List.of(key, otherKey));
            connection.destroy();
        }
    }

    @Test
    void realRevisionEntryWaitsBehindDeletionWithoutTakingCheckpointLockFirst() throws Exception {
        Long id = fixture();
        String goal = "S1 revision lock order";
        var plan = new com.example.server.dto.AgentState.AgentPlan(goal, List.of("test task"));
        checkpointService.savePlan(id, goal, plan);
        checkpointService.stageRevision(id, goal, plan);
        CountDownLatch deleteLocked = new CountDownLatch(1);
        CountDownLatch releaseDelete = new CountDownLatch(1);
        CompletableFuture<Void> deletion = CompletableFuture.runAsync(() ->
                lifecycle.markDeleted(id, 9000001L, List.of(), () -> {
                    deleteLocked.countDown();
                    await(releaseDelete);
                    checkpoints.deleteByMediaId(id);
                }));
        assertTrue(deleteLocked.await(5, TimeUnit.SECONDS));
        CompletableFuture<Boolean> revision = CompletableFuture.supplyAsync(() -> checkpointService.beginStagedRevision(id, goal));
        try {
            assertThrows(java.util.concurrent.TimeoutException.class, () -> revision.get(150, TimeUnit.MILLISECONDS));
        } finally {
            releaseDelete.countDown();
        }
        deletion.get(5, TimeUnit.SECONDS);
        var failed = assertThrows(java.util.concurrent.ExecutionException.class, () -> revision.get(5, TimeUnit.SECONDS));
        assertInstanceOf(NoSuchElementException.class, failed.getCause());
        assertDeletedWithoutBusinessData(id);
    }

    @Test
    void exhaustedCleanupPersistsUntilExplicitRetryAndNeverRestoresMedia() throws Exception {
        Long id = fixture();
        Long other = fixture();
        delete(id, List.of(new MediaCleanupResource("TEST", "only-this-media")));
        AtomicBoolean failing = new AtomicBoolean(true);
        AtomicInteger calls = new AtomicInteger();
        MediaCleanupHandler handler = handler(() -> {
            calls.incrementAndGet();
            if (failing.get()) throw new IllegalStateException("injected dependency failure");
        });
        worker(handler).cleanupNow(id);
        Thread.sleep(10);
        worker(handler).cleanupNow(id);
        assertEquals("EXHAUSTED", media.selectTombstone(id).getCleanupStatus());
        assertTrue(media.selectTombstone(id).getCleanupManifest().contains("IllegalStateException"));
        failing.set(false);
        worker(handler).cleanupNow(id);
        assertEquals(2, calls.get(), "新 worker 不能静默重置已耗尽预算");
        worker(handler).retryExhausted(id);
        worker(handler).cleanupNow(id);
        assertEquals(3, calls.get());
        assertEquals("DONE", media.selectTombstone(id).getCleanupStatus());
        assertDeletedWithoutBusinessData(id);
        assertTrue(lifecycle.isActive(other));
        assertThrows(NoSuchElementException.class, () -> worker(handler).retryExhausted(other));
    }

    private void writeAll(Long id) {
        lifecycle.withActiveMedia(id, () -> {
            repository.writeStandalone(id, "s1-test", "s1:test:" + id, "result", TaskStage.CONTEXT_COMPLETED, "checkpoint");
            MediaFile update = new MediaFile();
            update.setId(id);
            update.setAiSummary("summary");
            update.setTranscriptText("transcript");
            assertEquals(1, media.updateById(update));
            return null;
        });
    }

    private Long fixture() {
        MediaFile row = new MediaFile();
        row.setUserId(9000001L);
        row.setFilename("s1-integration.mp4");
        row.setStatus("COMPLETED");
        row.setFilePath("test://s1-owned-fixture");
        row.setUploadTime(LocalDateTime.now());
        assertEquals(1, media.insert(row));
        fixtures.add(row.getId());
        return row.getId();
    }

    private void delete(Long id, List<MediaCleanupResource> resources) {
        lifecycle.markDeleted(id, 9000001L, resources, () -> checkpoints.deleteByMediaId(id));
    }

    private void assertDeletedWithoutBusinessData(Long id) {
        assertFalse(lifecycle.isActive(id));
        assertTrue(media.selectTombstone(id).getDeleted());
        assertNull(media.selectTombstone(id).getAiSummary());
        assertNull(media.selectTombstone(id).getTranscriptText());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM agent_checkpoints WHERE media_id=?", Integer.class, id));
    }

    private MediaCleanupService worker(MediaCleanupHandler handler) {
        return new MediaCleanupService(media, lifecycle, transactions, List.of(handler), 2, 1);
    }

    private MediaCleanupHandler handler(Runnable cleanup) {
        return new MediaCleanupHandler() {
            public String kind() { return "TEST"; }
            public void clean(Long mediaId, String reference) { cleanup.run(); }
        };
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("测试事务屏障超时");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Configuration
    @EnableTransactionManagement
    @MapperScan(basePackageClasses = MediaFileMapper.class, annotationClass = Mapper.class)
    static class Config {
        @Bean DataSource dataSource() {
            return new DriverManagerDataSource(System.getenv("DB_URL"), System.getenv("DB_USERNAME"), System.getenv("DB_PASSWORD"));
        }
        @Bean(initMethod = "migrate") Flyway flyway(DataSource source) {
            return Flyway.configure().dataSource(source).load();
        }
        @Bean SqlSessionFactory sqlSessionFactory(DataSource source, Flyway flyway) throws Exception {
            var factory = new MybatisSqlSessionFactoryBean();
            factory.setDataSource(source);
            MybatisConfiguration configuration = new MybatisConfiguration();
            configuration.setMapUnderscoreToCamelCase(true);
            factory.setConfiguration(configuration);
            return factory.getObject();
        }
        @Bean PlatformTransactionManager transactionManager(DataSource source) { return new DataSourceTransactionManager(source); }
        @Bean JdbcTemplate jdbc(DataSource source) { return new JdbcTemplate(source); }
        @Bean ObjectMapper json() { return new ObjectMapper().findAndRegisterModules(); }
        @Bean MediaLifecycleService lifecycle(MediaFileMapper mapper, PlatformTransactionManager tx, ObjectMapper json) {
            return new MediaLifecycleService(mapper, tx, json);
        }
        @Bean AgentCheckpointRepository repository(MediaFileMapper unused, AgentCheckpointMapper mapper, ObjectMapper json, MediaLifecycleService lifecycle) {
            return new AgentCheckpointRepository(mock(StringRedisTemplate.class, org.mockito.Answers.RETURNS_DEEP_STUBS), json, mapper, lifecycle);
        }
        @Bean AgentCheckpointService checkpointService(AgentCheckpointRepository repository, ObjectMapper json, MediaLifecycleService lifecycle) {
            return new AgentCheckpointService(mock(StringRedisTemplate.class, org.mockito.Answers.RETURNS_DEEP_STUBS), json, repository, lifecycle);
        }
    }
}
