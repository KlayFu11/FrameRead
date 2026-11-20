package com.example.server.service;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class QdrantVectorStoreTest {
    @Test
    void cleanupFailureIsVisibleToTheDurableRetryWorker() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        server.start();
        try {
            QdrantVectorStore store = new QdrantVectorStore(true,
                    "http://127.0.0.1:" + server.getAddress().getPort(), "", "video_chunks");
            assertThrows(IllegalStateException.class, () -> store.deleteMedia(7L));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void cleanupOfAnAbsentCollectionIsAlreadyComplete() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.start();
        try {
            QdrantVectorStore store = new QdrantVectorStore(true,
                    "http://127.0.0.1:" + server.getAddress().getPort(), "", "video_chunks");
            assertDoesNotThrow(() -> store.deleteMedia(7L));
        } finally {
            server.stop(0);
        }
    }
}
