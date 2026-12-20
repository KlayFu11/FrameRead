package com.example.server.service;

import io.minio.GetObjectArgs;
import io.minio.GetObjectResponse;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

@Service
public class UploadObjectStore implements AutoCloseable {
    private static final Pattern KEY = Pattern.compile(
            "chunk-uploads/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/[A-Za-z0-9][A-Za-z0-9._-]{0,159}");

    private final MinioClient chunkClient;
    private final MinioClient mergeClient;
    private final String bucket;
    private final String endpoint;
    private final long chunkTimeoutMillis;
    private final long mergeTimeoutMillis;
    private final ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor();

    public UploadObjectStore(
            @Qualifier("uploadChunkMinioClient") MinioClient chunkClient,
            @Qualifier("uploadMergeMinioClient") MinioClient mergeClient,
            @Value("${minio.bucketName}") String bucket,
            @Value("${minio.endpoint}") String endpoint,
            @Value("${frameread.upload.chunk-io-timeout-ms:120000}") long chunkTimeoutMillis,
            @Value("${frameread.upload.merge-io-timeout-ms:600000}") long mergeTimeoutMillis) {
        this.chunkClient = chunkClient;
        this.mergeClient = mergeClient;
        this.bucket = bucket;
        this.endpoint = endpoint.replaceAll("/+$", "");
        this.chunkTimeoutMillis = validTimeout(chunkTimeoutMillis);
        this.mergeTimeoutMillis = validTimeout(mergeTimeoutMillis);
    }

    public String put(String key, InputStream input, long size, boolean merged) throws Exception {
        validateKey(key);
        Objects.requireNonNull(input, "input");
        if (size <= 0) throw new IllegalArgumentException("upload object must not be empty");
        long timeout = merged ? mergeTimeoutMillis : chunkTimeoutMillis;
        long deadline = deadline(timeout);
        return bounded(() -> {
            (merged ? mergeClient : chunkClient).putObject(PutObjectArgs.builder()
                    .bucket(bucket).object(key)
                    .stream(new DeadlineInput(input, deadline), size, -1)
                    .contentType(contentType(key, merged)).build());
            checkDeadline(deadline);
            return url(key);
        }, timeout);
    }

    public void copyTo(String key, OutputStream target) throws Exception {
        validateKey(key);
        Objects.requireNonNull(target, "target");
        long deadline = deadline(mergeTimeoutMillis);
        bounded(() -> {
            try (GetObjectResponse source = mergeClient.getObject(
                    GetObjectArgs.builder().bucket(bucket).object(key).build())) {
                source.transferTo(new DeadlineOutput(target, deadline));
                checkDeadline(deadline);
            }
            return null;
        }, mergeTimeoutMillis);
    }

    public void remove(String key) {
        validateKey(key);
        try {
            bounded(() -> {
                chunkClient.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(key).build());
                return null;
            }, Math.min(chunkTimeoutMillis, 30_000));
        } catch (Exception error) {
            throw new IllegalStateException("Upload object removal failed", error);
        }
    }

    public String url(String key) {
        validateKey(key);
        return endpoint + "/" + bucket + "/" + key;
    }

    private <T> T bounded(Callable<T> call, long timeoutMillis) throws Exception {
        Future<T> request = requests.submit(call);
        try {
            return request.get(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException error) {
            // multipart PUT 跨多个 HTTP call；本地截止仍不能证明远端写入已经结束。
            request.cancel(true);
            throw new IOException("Upload storage operation deadline exceeded; remote result is unknown", error);
        } catch (InterruptedException error) {
            request.cancel(true);
            Thread.currentThread().interrupt();
            throw error;
        } catch (ExecutionException error) {
            if (error.getCause() instanceof Exception cause) throw cause;
            if (error.getCause() instanceof Error cause) throw cause;
            throw new IllegalStateException("Upload storage operation failed", error.getCause());
        }
    }

    private static String contentType(String key, boolean merged) {
        if (!merged) return "application/octet-stream";
        int dot = key.lastIndexOf('.');
        if (dot < 0) return "application/octet-stream";
        return switch (key.substring(dot).toLowerCase(java.util.Locale.ROOT)) {
            case ".mp4", ".m4v" -> "video/mp4";
            case ".mov" -> "video/quicktime";
            case ".mkv" -> "video/x-matroska";
            case ".avi" -> "video/x-msvideo";
            case ".webm" -> "video/webm";
            default -> "application/octet-stream";
        };
    }

    private static void validateKey(String key) {
        if (key == null || !KEY.matcher(key).matches() || key.contains("..")) {
            throw new IllegalArgumentException("invalid upload object key");
        }
    }

    private static long validTimeout(long value) {
        if (value <= 0 || value > TimeUnit.HOURS.toMillis(24)) {
            throw new IllegalArgumentException("upload storage timeout must be within (0, 24h]");
        }
        return value;
    }

    private static long deadline(long millis) {
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
    }

    private static void checkDeadline(long deadline) throws IOException {
        if (Thread.currentThread().isInterrupted() || System.nanoTime() - deadline >= 0) {
            throw new IOException("Upload storage operation deadline exceeded; remote result is unknown");
        }
    }

    @Override
    @PreDestroy
    public void close() {
        requests.shutdownNow();
    }

    private static final class DeadlineInput extends FilterInputStream {
        private final long deadline;

        private DeadlineInput(InputStream input, long deadline) {
            super(input);
            this.deadline = deadline;
        }

        @Override
        public int read() throws IOException {
            checkDeadline(deadline);
            return in.read();
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            checkDeadline(deadline);
            return in.read(bytes, offset, length);
        }
    }

    private static final class DeadlineOutput extends FilterOutputStream {
        private final long deadline;

        private DeadlineOutput(OutputStream output, long deadline) {
            super(output);
            this.deadline = deadline;
        }

        @Override
        public void write(int value) throws IOException {
            checkDeadline(deadline);
            out.write(value);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            checkDeadline(deadline);
            out.write(bytes, offset, length);
        }
    }
}
