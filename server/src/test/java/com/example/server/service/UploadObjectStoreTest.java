package com.example.server.service;

import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.GetObjectArgs;
import io.minio.GetObjectResponse;
import io.minio.RemoveObjectArgs;
import okhttp3.Headers;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class UploadObjectStoreTest {
    private static final String KEY = "chunk-uploads/42956a8e-7621-4253-af91-b1c7df36f217/candidate-1.mp4";

    @Test
    void uploadCannotReportSuccessAfterItsTotalBudgetExpires() throws Exception {
        MinioClient chunk = mock(MinioClient.class);
        when(chunk.putObject(any(PutObjectArgs.class))).thenAnswer(call -> {
            Thread.sleep(1000);
            return null;
        });
        try (UploadObjectStore store = new UploadObjectStore(chunk, mock(MinioClient.class),
                "media", "http://localhost:9000", 40, 1000)) {
            assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
                IOException error = assertThrows(IOException.class,
                        () -> store.put(KEY, new ByteArrayInputStream(new byte[]{1}), 1, false));
                assertTrue(error.getMessage().contains("deadline"));
            });
        }
    }

    @Test
    void uploadedBytesAndRegisteredObjectKeyArePreserved() throws Exception {
        MinioClient chunk = mock(MinioClient.class);
        MinioClient merge = mock(MinioClient.class);
        AtomicReference<byte[]> uploaded = new AtomicReference<>();
        when(merge.putObject(any(PutObjectArgs.class))).thenAnswer(call -> {
            PutObjectArgs args = call.getArgument(0);
            assertEquals(KEY, args.object());
            assertEquals("media", args.bucket());
            uploaded.set(args.stream().readAllBytes());
            return null;
        });
        try (UploadObjectStore store = store(chunk, merge)) {
            assertEquals("http://localhost:9000/media/" + KEY,
                    store.put(KEY, new ByteArrayInputStream(new byte[]{3, 1, 4}), 3, true));
            assertArrayEquals(new byte[]{3, 1, 4}, uploaded.get());
            verifyNoInteractions(chunk);
        }
    }

    @Test
    void copyingReturnsExactObjectBytesAndClosesRemoteStream() throws Exception {
        MinioClient merge = mock(MinioClient.class);
        ByteArrayInputStream source = spy(new ByteArrayInputStream(new byte[]{2, 7, 1, 8}));
        when(merge.getObject(any(GetObjectArgs.class))).thenReturn(
                new GetObjectResponse(new Headers.Builder().build(), "media", "us-east-1", KEY, source));
        try (UploadObjectStore store = store(mock(MinioClient.class), merge)) {
            ByteArrayOutputStream target = new ByteArrayOutputStream();
            store.copyTo(KEY, target);
            assertArrayEquals(new byte[]{2, 7, 1, 8}, target.toByteArray());
            verify(source).close();
        }
    }

    @Test
    void externalFailureCannotBecomeSuccessfulUploadOrDeletion() throws Exception {
        MinioClient chunk = mock(MinioClient.class);
        IOException failure = new IOException("injected storage outage");
        when(chunk.putObject(any(PutObjectArgs.class))).thenThrow(failure);
        doThrow(failure).when(chunk).removeObject(any(RemoveObjectArgs.class));
        try (UploadObjectStore store = store(chunk, mock(MinioClient.class))) {
            assertSame(failure, assertThrows(IOException.class,
                    () -> store.put(KEY, new ByteArrayInputStream(new byte[]{1}), 1, false)));
            assertSame(failure, assertThrows(IllegalStateException.class, () -> store.remove(KEY)).getCause());
        }
    }

    @Test
    void operationsRejectKeysOutsideRegisteredUploadNamespaceBeforeIo() {
        MinioClient chunk = mock(MinioClient.class);
        MinioClient merge = mock(MinioClient.class);
        try (UploadObjectStore store = store(chunk, merge)) {
            for (String bad : List.of("media/1/original.mp4", "chunk-uploads/not-a-uuid/part-1",
                    KEY + "/another", KEY + "?versionId=old", KEY + "/../original", KEY + "%2fescape")) {
                assertThrows(IllegalArgumentException.class, () -> store.url(bad));
                assertThrows(IllegalArgumentException.class, () -> store.remove(bad));
                assertThrows(IllegalArgumentException.class,
                        () -> store.copyTo(bad, new ByteArrayOutputStream()));
                assertThrows(IllegalArgumentException.class,
                        () -> store.put(bad, new ByteArrayInputStream(new byte[]{1}), 1, false));
            }
            verifyNoInteractions(chunk, merge);
        }
    }

    @Test
    void mergedObjectsMapVideoContentTypesBySuffixWhileChunksStayOctetStream() throws Exception {
        MinioClient chunk = mock(MinioClient.class);
        MinioClient merge = mock(MinioClient.class);
        AtomicReference<String> capturedType = new AtomicReference<>();
        when(merge.putObject(any(PutObjectArgs.class))).thenAnswer(call -> {
            PutObjectArgs args = call.getArgument(0);
            capturedType.set(args.contentType());
            args.stream().readAllBytes();
            return null;
        });
        when(chunk.putObject(any(PutObjectArgs.class))).thenAnswer(call -> {
            PutObjectArgs args = call.getArgument(0);
            capturedType.set(args.contentType());
            args.stream().readAllBytes();
            return null;
        });
        String prefix = "chunk-uploads/42956a8e-7621-4253-af91-b1c7df36f217/candidate-";
        var expected = java.util.Map.of(
                "1.mp4", "video/mp4",
                "2.M4V", "video/mp4",
                "3.mov", "video/quicktime",
                "4.mkv", "video/x-matroska",
                "5.avi", "video/x-msvideo",
                "6.webm", "video/webm",
                "7.bin", "application/octet-stream",
                "8", "application/octet-stream"
        );
        try (UploadObjectStore store = store(chunk, merge)) {
            for (var entry : expected.entrySet()) {
                capturedType.set(null);
                store.put(prefix + entry.getKey(), new ByteArrayInputStream(new byte[]{1}), 1, true);
                assertEquals(entry.getValue(), capturedType.get(), "suffix=" + entry.getKey());
            }
            capturedType.set(null);
            store.put(prefix + "part.mp4", new ByteArrayInputStream(new byte[]{1}), 1, false);
            assertEquals("application/octet-stream", capturedType.get());
        }
    }

    private UploadObjectStore store(MinioClient chunk, MinioClient merge) {
        return new UploadObjectStore(chunk, merge, "media", "http://localhost:9000/", 1000, 1000);
    }
}
