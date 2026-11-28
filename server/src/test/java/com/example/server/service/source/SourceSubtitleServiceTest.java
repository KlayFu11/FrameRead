package com.example.server.service.source;

import com.example.server.config.SourceProperties;
import com.example.server.exception.SourceException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class SourceSubtitleServiceTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();
    private final SourceIdentity youtube = new SourceIdentity("YOUTUBE", "https://www.youtube.com/watch?v=abcdefghijk",
            "YOUTUBE", "abcdefghijk", null, "abcdefghijk", "Sample", 10.0, "Sample", false);

    @Test
    void publicContractUsesOwnedScratchSpaceAndPrivateStringUrl() throws Exception {
        SourceSubtitleService service = new SourceSubtitleService(new SourceProperties(), tool(json.readTree("""
                {"id":"abcdefghijk","subtitles":{"en":[{"ext":"vtt","url":"https://captions.example.com/one"}]}}
                """)), null);
        var candidates = service.list(youtube, Instant.now().plusSeconds(10));
        assertEquals("MANUAL", candidates.getFirst().type());
        assertEquals("https://captions.example.com/one", candidates.getFirst().privateUrl());
    }

    @Test
    void enumerationOnlyReturnsMetadataAndFetchReadsExactlyOneOriginal() throws Exception {
        AtomicInteger fetched = new AtomicInteger();
        SourceExecutor executor = tool(json.readTree("""
                {"id":"abcdefghijk","subtitles":{"zh-Hans":[{"ext":"json3","url":"https://captions.example.com/manual?signature=private"}]},
                 "automatic_captions":{"en":[{"ext":"vtt","url":"https://captions.example.com/auto"}]}}
                """));
        SourceHttp http = (uri, deadline) -> {
            fetched.incrementAndGet();
            assertEquals(URI.create("https://captions.example.com/auto"), uri);
            return new SourceHttp.Reply(uri, 200, "WEBVTT\n\n00:00.000 --> 00:01.000\ntext".getBytes(StandardCharsets.UTF_8));
        };
        SourceSubtitleService service = new SourceSubtitleService(new SourceProperties(), executor, http);
        var candidates = service.list(youtube, directory, Instant.now().plusSeconds(30));
        assertEquals(2, candidates.size());
        assertEquals(0, fetched.get());
        assertEquals("MANUAL", candidates.getFirst().type());
        assertEquals("zh-Hans", candidates.getFirst().language());
        assertFalse(candidates.getFirst().toString().contains("private"));
        assertFalse(json.writeValueAsString(candidates.getFirst()).contains("private"));
        assertEquals("https://captions.example.com/auto", candidates.get(1).privateUrl());
        assertTrue(service.fetch(candidates.get(1), Instant.now().plusSeconds(10)).bytes().length > 0);
        assertEquals(1, fetched.get());
    }

    @Test
    void anotherMemberIsRejectedBeforeAnyOriginalIsFetched() throws Exception {
        SourceSubtitleService service = new SourceSubtitleService(new SourceProperties(),
                tool(json.readTree("{\"id\":\"different01\",\"subtitles\":{}}")), null);
        assertEquals("NOT_SINGLE_VIDEO", assertThrows(SourceException.class,
                () -> service.list(youtube, directory, Instant.now().plusSeconds(10))).reason());
    }

    @Test
    void localAndGenericSourcesDoNotStartPlatformTools() {
        SourceSubtitleService service = new SourceSubtitleService(new SourceProperties(), null, null);
        assertEquals(0, service.list(null, directory, Instant.now().plusSeconds(10)).size());
        var generic = new SourceIdentity("GENERIC", null, null, null, null, null, null, null, null, false);
        assertEquals(0, service.list(generic, directory, Instant.now().plusSeconds(10)).size());
    }

    @Test
    void oversizedOrNonSuccessOriginalFailsWithoutTruncation() {
        SourceProperties properties = new SourceProperties();
        properties.setSubtitleMaxBytes(8);
        SourceHttp http = (uri, deadline) -> new SourceHttp.Reply(uri, 200, new byte[9]);
        SourceSubtitleService service = new SourceSubtitleService(properties, null, http);
        var candidate = new SubtitleCandidate("one", "en", "manual", "vtt", URI.create("https://captions.example.com/one"));
        assertEquals("SUBTITLE_TOO_LARGE", assertThrows(SourceException.class,
                () -> service.fetch(candidate, Instant.now().plusSeconds(10))).reason());
        SourceSubtitleService forbidden = new SourceSubtitleService(properties, null,
                (uri, deadline) -> new SourceHttp.Reply(uri, 403, new byte[0]));
        assertEquals("SUBTITLE_HTTP_403", assertThrows(SourceException.class,
                () -> forbidden.fetch(candidate, Instant.now().plusSeconds(10))).reason());
    }

    @Test
    void expiredBudgetCannotStartToolOrHttp() {
        SourceSubtitleService service = new SourceSubtitleService(new SourceProperties(), null, null);
        assertEquals("SOURCE_TIMEOUT", assertThrows(SourceException.class,
                () -> service.list(youtube, directory, Instant.now().minusMillis(1))).reason());
        assertEquals("SOURCE_TIMEOUT", assertThrows(SourceException.class,
                () -> service.fetch(new SubtitleCandidate("one", "en", "MANUAL", "vtt", "https://captions.example.com/one"),
                        Instant.now().minusMillis(1))).reason());
    }

    @Test
    void invalidLocalCredentialsKeepTheExistingEmptySelectionFallback() {
        var properties = new SourceProperties();
        properties.setBilibiliCookieFile(directory.resolve("missing-cookie").toString());
        var identity = new SourceIdentity("BILIBILI", "https://www.bilibili.com/video/BV1xx411c7mD?p=1",
                "BILIBILI", "BV1xx411c7mD", 1, "101", null, null, null, false);
        var controlled = new PublicSourceHttp(properties, new SourceNetworkPolicy(properties));
        SourceHttp http = new SourceHttp() {
            @Override public Reply get(URI uri, Instant deadline) {
                assertEquals("/x/web-interface/view", uri.getPath());
                return new Reply(uri, 200, "{\"code\":0,\"data\":{\"bvid\":\"BV1xx411c7mD\",\"pages\":[{\"page\":1,\"cid\":101}]}}".getBytes(StandardCharsets.UTF_8));
            }
            @Override public Reply getBilibiliPlayer(URI uri, Instant deadline) {
                return controlled.getBilibiliPlayer(uri, deadline);
            }
        };
        var selection = new com.example.server.service.SubtitleSelectionService(new SourceSubtitleService(properties, null, http), json);
        var result = selection.select(identity, directory);
        assertEquals("NONE", result.kind(), "the context builder retains responsibility for ASR fallback");
        assertEquals("ENUMERATION_FAILED", result.attempts().getFirst().outcome());
        assertEquals("BILIBILI_CREDENTIALS_INVALID", result.attempts().getFirst().reason());
    }

    @Test
    void onlyReconfirmedBilibiliPlayerUsesTheCredentialCapableRequest() {
        var identity = new SourceIdentity("BILIBILI", "https://www.bilibili.com/video/BV1xx411c7mD?p=1",
                "BILIBILI", "BV1xx411c7mD", 1, "101", null, null, null, false);
        var requests = new ArrayList<String>();
        SourceHttp http = new SourceHttp() {
            @Override public Reply get(URI uri, Instant deadline) {
                requests.add("anonymous:" + uri.getPath());
                String body = uri.getPath().endsWith("/view")
                        ? "{\"code\":0,\"data\":{\"bvid\":\"BV1xx411c7mD\",\"pages\":[{\"page\":1,\"cid\":101}]}}"
                        : "{\"body\":[]}";
                return new Reply(uri, 200, body.getBytes(StandardCharsets.UTF_8));
            }
            public Reply getBilibiliPlayer(URI uri, Instant deadline) {
                requests.add("player:" + uri.getPath());
                assertEquals("bvid=BV1xx411c7mD&cid=101", uri.getQuery());
                return new Reply(uri, 200, "{\"code\":0,\"data\":{\"subtitle\":{\"subtitles\":[{\"id_str\":\"one\",\"lan\":\"zh\",\"subtitle_url\":\"https://captions.example.com/one\"}]}}}".getBytes(StandardCharsets.UTF_8));
            }
        };
        var service = new SourceSubtitleService(new SourceProperties(), null, http);
        var candidates = service.list(identity, Instant.now().plusSeconds(10));
        service.fetch(candidates.getFirst(), Instant.now().plusSeconds(10));
        assertEquals(java.util.List.of("anonymous:/x/web-interface/view", "player:/x/player/wbi/v2", "anonymous:/one"), requests);
    }

    @Test
    void bilibiliReconfirmsSelectedPageAndRejectsAnotherPlayerMember() {
        var identity = new SourceIdentity("BILIBILI", "https://www.bilibili.com/video/BV1234567890?p=2",
                "BILIBILI", "BV1234567890", 2, "202", null, null, null, false);
        AtomicInteger requests = new AtomicInteger();
        SourceHttp http = (uri, deadline) -> {
            requests.incrementAndGet();
            String body = uri.getPath().endsWith("/view")
                    ? """
                      {"code":0,"data":{"bvid":"BV1234567890","pages":[{"page":1,"cid":101},{"page":2,"cid":202}]}}
                      """
                    : """
                      {"code":0,"data":{"cid":101,"subtitle":{"subtitles":[{"id_str":"one","lan":"zh","subtitle_url":"//captions.example.com/one"}]}}}
                      """;
            assertTrue(uri.getPath().endsWith("/view") || uri.getQuery().contains("cid=202"));
            return new SourceHttp.Reply(uri, 200, body.getBytes(StandardCharsets.UTF_8));
        };
        var service = new SourceSubtitleService(new SourceProperties(), null, http);
        assertEquals("NOT_SINGLE_VIDEO", assertThrows(SourceException.class,
                () -> service.list(identity, Instant.now().plusSeconds(10))).reason());
        assertEquals(2, requests.get());
    }

    @Test
    void bilibiliRechecksSelectedCidAndKeepsUnknownTrackTypeHonest() {
        var identity = new SourceIdentity("BILIBILI", "https://www.bilibili.com/video/BV1xx411c7mD?p=2",
                "BILIBILI", "BV1xx411c7mD", 2, "202", "Part two", 10.0, "Sample", false);
        var requests = new ArrayList<String>();
        SourceHttp http = (uri, deadline) -> {
            requests.add(uri.toString());
            String body = uri.getPath().endsWith("/view")
                    ? "{\"code\":0,\"data\":{\"bvid\":\"BV1xx411c7mD\",\"pages\":[{\"page\":1,\"cid\":101},{\"page\":2,\"cid\":202}]}}"
                    : "{\"code\":0,\"data\":{\"subtitle\":{\"subtitles\":[{\"id_str\":\"track-a\",\"lan\":\"zh-CN\",\"subtitle_url\":\"//captions.example.com/a\",\"ai_status\":0},{\"id_str\":\"track-b\",\"lan\":\"ai-en\",\"subtitle_url\":\"https://captions.example.com/b\"}]}}}";
            return new SourceHttp.Reply(uri, 200, body.getBytes(StandardCharsets.UTF_8));
        };
        var candidates = new SourceSubtitleService(new SourceProperties(), null, http)
                .list(identity, directory, Instant.now().plusSeconds(20));
        assertEquals(2, requests.size());
        assertTrue(requests.get(1).contains("cid=202"));
        assertEquals("UNKNOWN", candidates.getFirst().type());
        assertEquals("AUTO", candidates.get(1).type());
        assertEquals("en", candidates.get(1).language());
        assertEquals("https://captions.example.com/a", candidates.getFirst().privateUrl());
        assertEquals("json", candidates.getFirst().format());
    }

    @Test
    void changedBilibiliMemberStopsBeforeEnumeration() {
        var identity = new SourceIdentity("BILIBILI", "https://www.bilibili.com/video/BV1xx411c7mD?p=1",
                "BILIBILI", "BV1xx411c7mD", 1, "101", null, null, null, false);
        var requests = new AtomicInteger();
        SourceHttp http = (uri, deadline) -> {
            requests.incrementAndGet();
            return new SourceHttp.Reply(uri, 200,
                    "{\"code\":0,\"data\":{\"bvid\":\"BV1xx411c7mD\",\"pages\":[{\"page\":1,\"cid\":999}]}}".getBytes(StandardCharsets.UTF_8));
        };
        var service = new SourceSubtitleService(new SourceProperties(), null, http);
        assertEquals("NOT_SINGLE_VIDEO", assertThrows(SourceException.class,
                () -> service.list(identity, directory, Instant.now().plusSeconds(10))).reason());
        assertEquals(1, requests.get());
    }

    @Test
    void candidateIdsSurviveSignedUrlRefreshAndFormatOrderChanges() throws Exception {
        var first = new SourceSubtitleService(new SourceProperties(), tool(json.readTree("""
                {"id":"abcdefghijk","subtitles":{"en":[{"ext":"vtt","url":"https://captions.example.com/a?sig=old"},{"ext":"ass","url":"https://captions.example.com/b"}]}}
                """)), null).list(youtube, directory, Instant.now().plusSeconds(10));
        var refreshed = new SourceSubtitleService(new SourceProperties(), tool(json.readTree("""
                {"id":"abcdefghijk","subtitles":{"en":[{"ext":"ass","url":"https://captions.example.com/b"},{"ext":"vtt","url":"https://captions.example.com/a?sig=new"}]}}
                """)), null).list(youtube, directory, Instant.now().plusSeconds(10));
        assertEquals(2, first.size(), "format validation belongs to context adoption");
        assertEquals(first.getFirst().id(), refreshed.get(1).id());
        assertEquals(first.get(1).id(), refreshed.getFirst().id());
        assertNotEquals(first.getFirst().privateUrl(), refreshed.get(1).privateUrl());
    }

    @Test
    void controlledHttpEnforcesOriginalBoundAndRetriesAtMostThreeTimes() throws Exception {
        var requests = new AtomicInteger();
        var status = new AtomicInteger(503);
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            byte[] body = new byte[9];
            exchange.sendResponseHeaders(status.get(), body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var properties = new SourceProperties();
            properties.setSubtitleMaxBytes(8);
            var policy = new SourceNetworkPolicy(properties) {
                @Override public void approve(java.net.InetAddress address) {
                    if (!address.isLoopbackAddress()) super.approve(address);
                }
            };
            var http = new PublicSourceHttp(properties, policy, host -> java.util.List.of(java.net.InetAddress.getLoopbackAddress()));
            var service = new SourceSubtitleService(properties, null, http);
            var candidate = new SubtitleCandidate("one", "en", "MANUAL", "vtt", "http://captions.test:" + server.getAddress().getPort());
            assertThrows(SourceException.class, () -> service.fetch(candidate, Instant.now().plusSeconds(3)));
            assertEquals(3, requests.get());
            requests.set(0);
            status.set(200);
            var failure = assertThrows(SourceException.class, () -> service.fetch(candidate, Instant.now().plusSeconds(3)));
            assertEquals("SUBTITLE_TOO_LARGE", failure.reason());
            assertEquals("SUBTITLE", failure.stage());
            assertEquals(1, requests.get());
            requests.set(0);
            status.set(403);
            assertThrows(SourceException.class, () -> service.fetch(candidate, Instant.now().plusSeconds(3)));
            assertEquals(1, requests.get());
        } finally { server.stop(0); }
    }

    @Test
    void metadataLimitRejectsTheWholeEnumerationAndLateOriginalIsRejected() throws Exception {
        var properties = new SourceProperties();
        properties.setMetadataMaxBytes(80);
        var service = new SourceSubtitleService(properties, tool(json.readTree("""
                {"id":"abcdefghijk","subtitles":{"en":[{"ext":"vtt","url":"https://captions.example.com/one"}]}}
                """)), null);
        assertEquals("SUBTITLE_METADATA_TOO_LARGE", assertThrows(SourceException.class,
                () -> service.list(youtube, directory, Instant.now().plusSeconds(10))).reason());
        Instant deadline = Instant.now().plusMillis(40);
        SourceHttp late = (uri, limit) -> {
            assertEquals(deadline, limit, "a track cannot reset the caller's remaining budget");
            try { Thread.sleep(80); }
            catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new AssertionError(error); }
            return new SourceHttp.Reply(uri, 200, new byte[]{1});
        };
        var lateService = new SourceSubtitleService(new SourceProperties(), null, late);
        assertEquals("SOURCE_TIMEOUT", assertThrows(SourceException.class,
                () -> lateService.fetch(new SubtitleCandidate("one", "en", "MANUAL", "vtt", "https://captions.example.com/one"), deadline)).reason());
    }

    @Test
    void settledExecutionRemovesNestedScratchDirectory() throws Exception {
        var metadata = json.readTree("{\"id\":\"abcdefghijk\",\"subtitles\":{}}");
        AtomicReference<Path> scratch = new AtomicReference<>();
        SourceExecutor executor = new SourceExecutor() {
            @Override public JsonNode inspect(String url, Path path, Instant deadline) { throw new AssertionError("generic inspection not required"); }
            @Override public JsonNode inspectSubtitles(String url, Path path, Instant deadline) {
                scratch.set(path);
                try {
                    Files.createDirectories(path.resolve("work").resolve("nested"));
                    Files.writeString(path.resolve("work").resolve("nested").resolve("source.json"), "nested");
                    Files.writeString(path.resolve("executor-container"), "container");
                } catch (IOException error) {
                    throw new AssertionError(error);
                }
                return metadata;
            }
            @Override public ToolDownload download(String url, Path path, Instant deadline) { throw new AssertionError("video must not download"); }
            @Override public boolean executionSettled(Path path) { return true; }
        };

        new SourceSubtitleService(new SourceProperties(), executor, null)
                .list(youtube, Instant.now().plusSeconds(10));

        assertNotNull(scratch.get());
        assertFalse(Files.exists(scratch.get()), "a settled scratch tree should be removed recursively");
    }

    @Test
    void unsettledExecutionPreservesNestedScratchAndContainerMarker() throws Exception {
        var metadata = json.readTree("{\"id\":\"abcdefghijk\",\"subtitles\":{}}");
        AtomicReference<Path> scratch = new AtomicReference<>();
        SourceExecutor executor = new SourceExecutor() {
            @Override public JsonNode inspect(String url, Path path, Instant deadline) { throw new AssertionError("generic inspection not required"); }
            @Override public JsonNode inspectSubtitles(String url, Path path, Instant deadline) {
                scratch.set(path);
                try {
                    Files.createDirectories(path.resolve("work").resolve("nested"));
                    Files.writeString(path.resolve("work").resolve("nested").resolve("source.json"), "nested");
                    Files.writeString(path.resolve("executor-container"), "container");
                } catch (IOException error) {
                    throw new AssertionError(error);
                }
                return metadata;
            }
            @Override public ToolDownload download(String url, Path path, Instant deadline) { throw new AssertionError("video must not download"); }
            @Override public boolean executionSettled(Path path) { return false; }
        };

        try {
            new SourceSubtitleService(new SourceProperties(), executor, null)
                    .list(youtube, Instant.now().plusSeconds(10));

            assertNotNull(scratch.get());
            assertTrue(Files.isDirectory(scratch.get()));
            assertTrue(Files.exists(scratch.get().resolve("work").resolve("nested").resolve("source.json")));
            assertTrue(Files.exists(scratch.get().resolve("executor-container")));
        } finally {
            if (scratch.get() != null) {
                Files.deleteIfExists(scratch.get().resolve("work").resolve("nested").resolve("source.json"));
                Files.deleteIfExists(scratch.get().resolve("work").resolve("nested"));
                Files.deleteIfExists(scratch.get().resolve("work"));
                Files.deleteIfExists(scratch.get().resolve("executor-container"));
                Files.deleteIfExists(scratch.get());
            }
        }
    }

    private SourceExecutor tool(JsonNode metadata) {
        return new SourceExecutor() {
            @Override public JsonNode inspect(String url, Path path, Instant deadline) { throw new AssertionError("generic inspection not required"); }
            @Override public JsonNode inspectSubtitles(String url, Path path, Instant deadline) { return metadata; }
            @Override public ToolDownload download(String url, Path path, Instant deadline) { throw new AssertionError("video must not download"); }
            @Override public boolean executionSettled(Path path) { return true; }
        };
    }
}
