package com.example.server.service;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** 续租失败后保留失败事实，调用方在后续副作用前检查。 */
public final class MaterialLeaseHeartbeat implements AutoCloseable {
    private final ScheduledExecutorService executor;
    private final AtomicReference<RuntimeException> failure = new AtomicReference<>();

    public MaterialLeaseHeartbeat(Runnable renewal) {
        renewal.run();
        executor = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "material-lease-renewal");
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleWithFixedDelay(() -> {
            if (failure.get() != null) return;
            try { renewal.run(); }
            catch (RuntimeException error) { failure.compareAndSet(null, error); }
        }, 30, 30, TimeUnit.SECONDS);
    }

    public void check() {
        RuntimeException error = failure.get();
        if (error != null) throw error;
    }

    @Override
    public void close() { executor.shutdownNow(); }
}
