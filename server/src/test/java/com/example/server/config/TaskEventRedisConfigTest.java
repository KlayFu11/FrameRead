package com.example.server.config;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class TaskEventRedisConfigTest {
    private final TaskEventRedisConfig config = new TaskEventRedisConfig();

    @Test
    void saturatedListenerDropsWorkWithoutRunningItOnTheRedisCaller() {
        var executor = config.taskEventRedisExecutor();
        var release = new CountDownLatch(1);
        var rejectedRan = new AtomicBoolean();
        executor.initialize();
        try {
            assertEquals(2, executor.getCorePoolSize());
            assertEquals(4, executor.getMaxPoolSize());
            assertEquals(200, executor.getQueueCapacity());
            // 占住全部工作线程并填满队列，下一次提交必定拒载。
            for (int i = 0; i < 204; i++) executor.execute(() -> awaitRelease(release));
            assertEquals(200, executor.getQueueSize());
            executor.execute(() -> rejectedRan.set(true));
            assertFalse(rejectedRan.get());
        } finally {
            release.countDown();
            executor.shutdown();
        }
        assertFalse(rejectedRan.get());
    }

    @Test
    void reconnectStartsWhileSubscriptionIsStillRunning() throws Exception {
        var executor = config.taskEventSubscriptionExecutor();
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var reconnected = new CountDownLatch(1);
        executor.initialize();
        try {
            assertEquals(2, executor.getCorePoolSize());
            assertEquals(2, executor.getMaxPoolSize());
            assertInstanceOf(SynchronousQueue.class, executor.getThreadPoolExecutor().getQueue());
            executor.execute(() -> {
                started.countDown();
                awaitRelease(release);
            });
            assertTrue(started.await(3, TimeUnit.SECONDS));
            executor.execute(reconnected::countDown);
            assertTrue(reconnected.await(3, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            executor.shutdown();
        }
    }

    private static void awaitRelease(CountDownLatch release) {
        try {
            release.await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
