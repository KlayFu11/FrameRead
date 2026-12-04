package com.example.server.service.source;

import com.example.server.config.SourceProperties;
import com.example.server.exception.SourceException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Instant;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class PublicSourceHttpTest {
    @TempDir Path directory;

    @Test
    void cookieIsSentOnlyToTheInitialApprovedPlayerRequestAndNeverRedirects() throws Exception {
        var properties = configuredCookie();
        var requests = new ArrayList<okhttp3.Request>();
        var lookups = new ArrayList<String>();
        var http = intercepted(properties, requests, lookups, true);
        var reply = http.getBilibiliPlayer(URI.create("https://api.bilibili.com/x/player/wbi/v2?bvid=BV1xx411c7mD&cid=101"), Instant.now().plusSeconds(5));
        assertEquals(200, reply.status());
        assertEquals(3, requests.size());
        assertEquals("SESSDATA=synthetic-only", requests.getFirst().header("Cookie"));
        assertNull(requests.get(1).header("Cookie"), "even a same-endpoint redirect loses the credentials");
        assertNull(requests.get(2).header("Cookie"), "a different host must remain anonymous");
        assertEquals(List.of("api.bilibili.com", "api.bilibili.com", "captions.example.com"), lookups);
    }

    @Test
    void credentialCapableRedirectStillRejectsPrivateDnsBeforeTheNextRequest() throws Exception {
        var properties = configuredCookie();
        var requests = new AtomicInteger();
        var http = new PublicSourceHttp(properties, new SourceNetworkPolicy(properties),
                host -> List.of(InetAddress.getByName(host.equals("api.bilibili.com") ? "8.8.8.8" : "127.0.0.1"))) {
            @Override okhttp3.OkHttpClient client(URI uri, List<InetAddress> addresses, Instant deadline) {
                return super.client(uri, addresses, deadline).newBuilder().addInterceptor(chain -> {
                    requests.incrementAndGet();
                    assertEquals("SESSDATA=synthetic-only", chain.request().header("Cookie"));
                    return new okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                            .message("fixture").code(302).header("Location", "https://private.example.com/caption")
                            .body(okhttp3.ResponseBody.create("", okhttp3.MediaType.get("text/plain"))).build();
                }).build();
            }
        };
        assertEquals("NETWORK_TARGET_REJECTED", assertThrows(SourceException.class, () -> http.getBilibiliPlayer(
                URI.create("https://api.bilibili.com/x/player/wbi/v2"), Instant.now().plusSeconds(5))).reason());
        assertEquals(1, requests.get());
    }

    @Test
    void unconfiguredPlayerAndAllGenericRequestsRemainAnonymous() throws Exception {
        var requests = new ArrayList<okhttp3.Request>();
        var anonymous = intercepted(new SourceProperties(), requests, new ArrayList<>(), false);
        anonymous.getBilibiliPlayer(URI.create("https://api.bilibili.com:443/x/player/wbi/v2?cid=101"), Instant.now().plusSeconds(5));
        var configured = intercepted(configuredCookie(), requests, new ArrayList<>(), false);
        for (String uri : List.of("https://api.bilibili.com/x/player/wbi/v2", "https://api.bilibili.com/x/web-interface/view",
                "https://captions.example.com/one", "http://api.bilibili.com/x/player/wbi/v2")) {
            configured.get(URI.create(uri), Instant.now().plusSeconds(5));
        }
        assertEquals(5, requests.size());
        assertTrue(requests.stream().allMatch(request -> request.header("Cookie") == null));
    }

    @Test
    void credentialCapableEntryRejectsAnyOtherTargetBeforeFileReadOrDns() {
        var properties = new SourceProperties();
        properties.setBilibiliCookieFile(directory.resolve("missing").toString());
        var requests = new ArrayList<okhttp3.Request>();
        var lookups = new ArrayList<String>();
        var http = intercepted(properties, requests, lookups, false);
        for (String uri : List.of("http://api.bilibili.com/x/player/wbi/v2", "https://api.bilibili.com:444/x/player/wbi/v2",
                "https://other.example/x/player/wbi/v2", "https://api.bilibili.com/x/web-interface/view",
                "https://api.bilibili.com/x/player/wbi/v2/", "https://api.bilibili.com/x/player/wbi/%762",
                "https://user@api.bilibili.com/x/player/wbi/v2", "https://api.bilibili.com/x/player/wbi/v2#secret")) {
            assertEquals("NETWORK_TARGET_REJECTED", assertThrows(SourceException.class,
                    () -> http.getBilibiliPlayer(URI.create(uri), Instant.now().plusSeconds(5))).reason());
        }
        assertTrue(requests.isEmpty());
        assertTrue(lookups.isEmpty());
    }

    @Test
    void configuredPlayerStillRejectsPrivateDnsAndExpiredBudget() throws Exception {
        var properties = configuredCookie();
        var http = new PublicSourceHttp(properties, new SourceNetworkPolicy(properties),
                host -> List.of(InetAddress.getLoopbackAddress()));
        URI uri = URI.create("https://api.bilibili.com/x/player/wbi/v2");
        assertEquals("NETWORK_TARGET_REJECTED", assertThrows(SourceException.class,
                () -> http.getBilibiliPlayer(uri, Instant.now().plusSeconds(5))).reason());
        assertEquals("SOURCE_TIMEOUT", assertThrows(SourceException.class,
                () -> http.getBilibiliPlayer(uri, Instant.now().minusSeconds(1))).reason());
    }

    private SourceProperties configuredCookie() throws Exception {
        Path file = directory.resolve("bilibili-cookie.txt");
        Files.writeString(file, "SESSDATA=synthetic-only");
        var properties = new SourceProperties();
        properties.setBilibiliCookieFile(file.toString());
        return properties;
    }

    private PublicSourceHttp intercepted(SourceProperties properties, List<okhttp3.Request> requests,
                                         List<String> lookups, boolean redirects) {
        return new PublicSourceHttp(properties, new SourceNetworkPolicy(properties), host -> {
            lookups.add(host);
            return List.of(InetAddress.getByName("8.8.8.8"));
        }) {
            @Override okhttp3.OkHttpClient client(URI uri, List<InetAddress> addresses, Instant deadline) {
                return super.client(uri, addresses, deadline).newBuilder().addInterceptor(chain -> {
                    var request = chain.request();
                    requests.add(request);
                    var response = new okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1)
                            .message("fixture").code(200).body(okhttp3.ResponseBody.create("{}", okhttp3.MediaType.get("application/json")));
                    if (redirects && requests.size() <= 2) response.code(302).header("Location", requests.size() == 1
                            ? "https://api.bilibili.com/x/player/wbi/v2?redirected=1" : "https://captions.example.com/one");
                    return response.build();
                }).build();
            }
        };
    }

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
