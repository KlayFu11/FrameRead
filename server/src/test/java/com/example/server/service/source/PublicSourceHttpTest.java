package com.example.server.service.source;

import com.example.server.config.SourceProperties;
import com.example.server.exception.SourceException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class PublicSourceHttpTest {
    @Test
    void upstreamRateLimitIsReturnedWithoutRetryingAKnownRestriction() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(429, -1);
            exchange.close();
        });
        server.start();
        try {
            SourceProperties properties = new SourceProperties();
            PublicSourceHttp http = new PublicSourceHttp(properties, loopbackOnlyForThisTest(properties),
                    host -> List.of(InetAddress.getByName("127.0.0.1")));
            assertEquals(429, http.get(URI.create("http://limited.test:" + server.getAddress().getPort()),
                    Instant.now().plusSeconds(3)).status());
            assertEquals(1, requests.get());
        } finally { server.stop(0); }
    }

    @Test
    void eachRedirectConnectsOnlyToTheAddressesApprovedForItsOriginalHost() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<String> hosts = new ArrayList<>();
        List<String> lookups = new ArrayList<>();
        int port = server.getAddress().getPort();
        server.createContext("/", exchange -> {
            hosts.add(exchange.getRequestHeaders().getFirst("Host"));
            if (exchange.getRequestURI().getPath().equals("/start")) {
                exchange.getResponseHeaders().set("Location", "http://next.test:" + port + "/end");
                exchange.sendResponseHeaders(302, -1);
            } else {
                byte[] body = "confirmed".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.start();
        try {
            SourceProperties properties = new SourceProperties();
            PublicSourceHttp http = new PublicSourceHttp(properties, loopbackOnlyForThisTest(properties), host -> {
                lookups.add(host);
                return List.of(InetAddress.getByName("127.0.0.1"));
            });
            SourceHttp.Reply reply = http.get(URI.create("http://first.test:" + port + "/start"), Instant.now().plusSeconds(3));
            assertEquals(200, reply.status());
            assertEquals(List.of("first.test", "next.test"), lookups);
            assertEquals(List.of("first.test:" + port, "next.test:" + port), hosts);
            assertEquals("confirmed", new String(reply.body(), java.nio.charset.StandardCharsets.UTF_8));
        } finally { server.stop(0); }
    }

    @Test
    void mixedPublicAndPrivateDnsAnswerIsRejectedBeforeConnecting() throws Exception {
        AtomicInteger connected = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> { connected.incrementAndGet(); exchange.close(); });
        server.start();
        try {
            SourceProperties properties = new SourceProperties();
            PublicSourceHttp http = new PublicSourceHttp(properties, loopbackOnlyForThisTest(properties), host ->
                    List.of(InetAddress.getByName("127.0.0.1"), InetAddress.getByName("10.0.0.1")));
            SourceException failure = assertThrows(SourceException.class, () -> http.get(
                    URI.create("http://mixed.test:" + server.getAddress().getPort()), Instant.now().plusSeconds(3)));
            assertEquals("NETWORK_TARGET_REJECTED", failure.reason());
            assertEquals(0, connected.get());
        } finally { server.stop(0); }
    }

    @Test
    void dnsResolutionCannotOutliveThePerRequestDeadline() {
        SourceProperties properties = new SourceProperties();
        properties.setHttpMs(30);
        PublicSourceHttp http = new PublicSourceHttp(properties, new SourceNetworkPolicy(properties), host -> {
            try { Thread.sleep(1000); }
            catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
            return List.of();
        });
        long started = System.nanoTime();
        SourceException failure = assertThrows(SourceException.class, () -> http.get(
                URI.create("https://slow.test"), Instant.now().plusSeconds(2)));
        assertEquals("SOURCE_TIMEOUT", failure.reason());
        assertTrue((System.nanoTime() - started) / 1_000_000 < 800);
    }

    private SourceNetworkPolicy loopbackOnlyForThisTest(SourceProperties properties) {
        return new SourceNetworkPolicy(properties) {
            @Override public void approve(InetAddress address) {
                if (address.getHostAddress().equals("127.0.0.1")) return;
                super.approve(address);
            }
        };
    }

    @Test
    void subtitleBodyUsesAnExplicitBoundWithoutRaisingTheMetadataBound() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] bytes = new byte[33];
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            SourceProperties properties = new SourceProperties();
            properties.setMetadataMaxBytes(32);
            var http = new PublicSourceHttp(properties, loopbackOnlyForThisTest(properties),
                    host -> List.of(InetAddress.getByName("127.0.0.1")));
            URI uri = URI.create("http://captions.test:" + server.getAddress().getPort());
            assertEquals(33, http.get(uri, Instant.now().plusSeconds(3), 64).body().length);
            assertEquals("SOURCE_RESPONSE_TOO_LARGE", assertThrows(SourceException.class,
                    () -> http.get(uri, Instant.now().plusSeconds(3))).reason());
        } finally { server.stop(0); }
    }
}
