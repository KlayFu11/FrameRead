package com.example.server.service;

import com.sun.net.httpserver.HttpServer;
import io.minio.MinioClient;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class UrlImportObjectStoreTest {
    @TempDir Path directory;

    @Test
    void timedOutPutRemainsActiveAndOnlyALateSuccessfulResponseSettlesIt() throws Exception {
        HttpServer remote = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        CountDownLatch received = new CountDownLatch(1), respond = new CountDownLatch(1), settled = new CountDownLatch(1);
        AtomicReference<byte[]> bytes = new AtomicReference<>();
        remote.createContext("/", exchange -> {
            bytes.set(exchange.getRequestBody().readAllBytes());
            received.countDown();
            try {
                if (!respond.await(5, TimeUnit.SECONDS)) throw new IOException("test response was not released");
                exchange.getResponseHeaders().set("ETag", "\"0123456789abcdef0123456789abcdef\"");
                exchange.sendResponseHeaders(200, -1);
            } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
            finally { exchange.close(); }
        });
        remote.start();
        String endpoint = "http://127.0.0.1:" + remote.getAddress().getPort();
        MinioClient client = MinioClient.builder().endpoint(endpoint).region("us-east-1")
                .credentials("fixture-access", "fixture-secret")
                .httpClient(new OkHttpClient.Builder().retryOnConnectionFailure(false).callTimeout(Duration.ofSeconds(5)).build()).build();
        String key = "url-imports/72bed608-7730-46b5-8496-af9cd4eb516d/original";
        try (var objects = new UrlImportObjectStore(client, client, "fixture", endpoint)) {
            Path file = Files.write(directory.resolve("video.mp4"), new byte[]{1, 2, 3, 4, 5});
            assertThrows(IOException.class, () -> objects.put(key, file, Instant.now().plusSeconds(1), settled::countDown));
            assertTrue(received.await(1, TimeUnit.SECONDS));
            assertEquals(1, settled.getCount());
            assertTrue(objects.isActive(key));
            respond.countDown();
            assertTrue(settled.await(3, TimeUnit.SECONDS));
            assertArrayEquals(new byte[]{1, 2, 3, 4, 5}, bytes.get());
        } finally { respond.countDown(); remote.stop(0); }
    }
}
