package com.example.server.service;

import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Service
public class UrlImportObjectStore implements AutoCloseable {
    private final MinioClient writer;
    private final MinioClient cleaner;
    private final String bucket, endpoint;
    private final ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor();
    private final Set<String> active = ConcurrentHashMap.newKeySet();

    public UrlImportObjectStore(@Qualifier("urlImportMinioClient") MinioClient writer,
                                @Qualifier("boundedMinioClient") MinioClient cleaner,
                                @Value("${minio.bucketName}") String bucket,
                                @Value("${minio.endpoint}") String endpoint) {
        this.writer = writer; this.cleaner = cleaner; this.bucket = bucket;
        this.endpoint = endpoint.replaceAll("/+$", "");
    }

    public String put(String key, Path file, Instant deadline, Runnable settled) throws Exception {
        validateKey(key);
        long remaining = deadline.toEpochMilli() - System.currentTimeMillis();
        if (remaining <= 0) throw new IOException("Object deadline has ended before transmission");
        if (!active.add(key)) throw new IllegalStateException("Object writer is already running");
        var future = requests.submit(() -> {
            try (InputStream source = new DeadlineInput(Files.newInputStream(file), deadline)) {
                writer.putObject(PutObjectArgs.builder().bucket(bucket).object(key)
                        .stream(source, Files.size(file), -1).contentType("application/octet-stream").build());
                // 明确成功才结算；超时或失败均不能推定远端没有迟到写入。
                settled.run();
                return url(key);
            } finally { active.remove(key); }
        });
        try { return future.get(remaining, TimeUnit.MILLISECONDS); }
        catch (TimeoutException error) {
            // 保留工作线程以接收明确成功及结算回写，取消 Future 不能证明远端停止。
            throw new IOException("Object storage deadline exceeded; result is unknown", error);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt(); throw error;
        } catch (ExecutionException error) {
            if (error.getCause() instanceof Exception cause) throw cause;
            throw new IllegalStateException("Object storage failed", error.getCause());
        }
    }

    public boolean isActive(String key) { validateKey(key); return active.contains(key); }

    public String url(String key) { validateKey(key); return endpoint + "/" + bucket + "/" + key; }

    public void remove(String key) throws Exception {
        validateKey(key);
        cleaner.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(key).build());
    }

    private static void validateKey(String key) {
        if (key == null || !key.matches("url-imports/[0-9a-f-]{36}/original"))
            throw new IllegalArgumentException("Invalid source object key");
        UrlImportStore.validateId(key.substring(12, 48));
    }

    @PreDestroy
    public void close() { requests.shutdown(); }

    private static class DeadlineInput extends FilterInputStream {
        private final Instant deadline;
        DeadlineInput(InputStream input, Instant deadline) { super(input); this.deadline = deadline; }
        private void check() throws IOException {
            if (Thread.currentThread().isInterrupted() || !Instant.now().isBefore(deadline))
                throw new IOException("Object input deadline exceeded");
        }
        @Override public int read() throws IOException { check(); return in.read(); }
        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            check(); return in.read(bytes, offset, length);
        }
    }
}
