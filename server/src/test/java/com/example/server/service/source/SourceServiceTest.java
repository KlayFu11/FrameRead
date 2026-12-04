package com.example.server.service.source;

import com.example.server.config.SourceProperties;
import com.example.server.exception.SourceException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.nio.file.Files;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SourceServiceTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void pureYoutubePlaylistIsRejectedBeforeAnyToolRuns() {
        SourceService service = new SourceService(new SourceProperties(), null, new NeverRun());
        SourceException failure = assertThrows(SourceException.class, () -> service.resolve(
                "https://www.youtube.com/playlist?list=PLabc", directory, Instant.now().plusSeconds(30)));
        assertEquals("NOT_SINGLE_VIDEO", failure.reason());
        assertEquals("INPUT", failure.stage());
    }

    @Test
    void youtubeWithListAndTimeDownloadsTheConfirmedFullVideoAndRejectsAnotherMember() throws Exception {
        JsonNode confirmed = json.readTree("{\"id\":\"BaW_jenozKc\",\"title\":\"Known sample\",\"duration\":10.0}");
        JsonNode wrong = json.readTree("{\"id\":\"jNQXAC9IVRw\"}");
        Path file = Files.write(directory.resolve("video.mp4"), new byte[]{1, 2, 3});
        SourceExecutor tool = new SourceExecutor() {
            @Override public JsonNode inspect(String url, Path target, Instant deadline) {
                assertEquals("https://www.youtube.com/watch?v=BaW_jenozKc", url);
                return confirmed;
            }
            @Override public ToolDownload download(String url, Path target, Instant deadline) { return new ToolDownload(file, wrong); }
            @Override public boolean executionSettled(Path target) { return true; }
        };
        SourceService service = new SourceService(new SourceProperties(), null, tool);
        ResolvedSource source = service.resolve("https://youtu.be/BaW_jenozKc?list=PLabc&t=8&sig=private", directory, Instant.now().plusSeconds(30));
        assertEquals("https://www.youtube.com/watch?v=BaW_jenozKc", source.identity().canonicalUrl());
        assertEquals("BaW_jenozKc", source.identity().videoId());
        assertEquals(true, source.identity().inputRedacted());
        SourceException failure = assertThrows(SourceException.class, () -> service.download(source, directory, Instant.now().plusSeconds(30)));
        assertEquals("NOT_SINGLE_VIDEO", failure.reason());
        assertEquals("DOWNLOAD", failure.stage());
    }

    @Test
    void avAliasAndSelectedPartAreConfirmedByJavaBeforeToolDownload() throws Exception {
        JsonNode toolData = json.readTree("{\"id\":\"BV1xx411c7mD_p2\",\"webpage_url\":\"https://www.bilibili.com/video/BV1xx411c7mD?p=2\"}");
        SourceHttp http = (uri, deadline) -> {
            assertEquals("https://api.bilibili.com/x/web-interface/view?aid=170001", uri.toString());
            return new SourceHttp.Reply(uri, 200, "{\"code\":0,\"data\":{\"bvid\":\"BV1xx411c7mD\",\"aid\":170001,\"pages\":[{\"page\":1,\"cid\":101},{\"page\":2,\"cid\":202,\"part\":\"Part two\",\"duration\":15}]}}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        };
        SourceExecutor tool = new NeverRun() {
            @Override public JsonNode inspect(String url, Path target, Instant deadline) {
                assertEquals("https://www.bilibili.com/video/BV1xx411c7mD?p=2", url);
                return toolData;
            }
        };
        SourceService service = new SourceService(new SourceProperties(), http, tool);
        ResolvedSource source = service.resolve("https://www.bilibili.com/video/av170001?p=2&t=7", directory, Instant.now().plusSeconds(30));
        assertEquals("BV1xx411c7mD", source.identity().videoId());
        assertEquals(2, source.identity().part());
        assertEquals("202", source.identity().memberId());
        assertEquals("Part two", source.identity().title());
    }

    @Test
    void localizedBilibiliPathPreservesTheSelectedPartAndCanonicalMember() throws Exception {
        SourceHttp http = (uri, deadline) -> {
            assertEquals("https://api.bilibili.com/x/web-interface/view?bvid=BV1xx411c7mD", uri.toString());
            return new SourceHttp.Reply(uri, 200, "{\"code\":0,\"data\":{\"bvid\":\"BV1xx411c7mD\",\"pages\":[{\"page\":1,\"cid\":101},{\"page\":2,\"cid\":202,\"part\":\"Part two\",\"duration\":15}]}}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        };
        SourceExecutor tool = new NeverRun() {
            @Override public JsonNode inspect(String url, Path target, Instant deadline) {
                assertEquals("https://www.bilibili.com/video/BV1xx411c7mD?p=2", url);
                return json.createObjectNode().put("id", "BV1xx411c7mD_p2")
                        .put("webpage_url", "https://www.bilibili.com/video/BV1xx411c7mD?p=2");
            }
        };
        ResolvedSource source = new SourceService(new SourceProperties(), http, tool).resolve(
                "https://www.bilibili.com/zh-Hans/video/BV1xx411c7mD/?spm_id_from=333&p=2",
                directory, Instant.now().plusSeconds(30));
        assertEquals("https://www.bilibili.com/video/BV1xx411c7mD?p=2", source.identity().canonicalUrl());
        assertEquals("BV1xx411c7mD", source.identity().videoId());
        assertEquals(2, source.identity().part());
        assertEquals("202", source.identity().memberId());
        assertEquals("BV1xx411c7mD_p2", source.downloadId());
    }

    @Test
    void genericSignedInputPersistsOnlyHostAndWrongToolMemberCannotBePublished() throws Exception {
        JsonNode data = json.readTree("{\"id\":\"opaque-id\",\"title\":\"Direct sample\"}");
        SourceExecutor tool = new NeverRun() {
            @Override public JsonNode inspect(String url, Path target, Instant deadline) { return data; }
        };
        ResolvedSource source = new SourceService(new SourceProperties(), null, tool).resolve(
                "https://videos.example.com/private-path/video.mp4?X-Amz-Signature=secret", directory, Instant.now().plusSeconds(30));
        assertEquals("https://videos.example.com", source.identity().inputDisplay());
        assertEquals("GENERIC", source.identity().sourceType());
        assertEquals(null, source.identity().videoId());
        assertEquals(true, source.identity().inputRedacted());
    }

    @Test
    void configuredRuntimeMissingFailsClosedAndDoesNotStartHostTool() {
        SourceProperties properties = new SourceProperties();
        SourceService service = new SourceService(properties, null, new BoundedSourceExecutor(properties));
        SourceException failure = assertThrows(SourceException.class, () -> service.resolve("https://youtu.be/BaW_jenozKc", directory, Instant.now().plusSeconds(30)));
        assertEquals("SOURCE_FETCH_UNAVAILABLE", failure.reason());
        assertEquals("RESOLUTION", failure.stage());
        assertEquals(true, service.executionSettled(directory));
    }

    @Test
    void memberIdentityCannotBeTruncatedIntoAnApparentlyMatchingMember() {
        JsonNode metadata = json.createObjectNode().put("id", "x".repeat(128) + "different-member");
        SourceExecutor tool = new NeverRun() {
            @Override public JsonNode inspect(String url, Path target, Instant deadline) { return metadata; }
        };
        SourceException failure = assertThrows(SourceException.class, () ->
                new SourceService(new SourceProperties(), null, tool).resolve(
                        "https://example.com/video", directory, Instant.now().plusSeconds(30)));
        assertEquals("NOT_SINGLE_VIDEO", failure.reason());
    }

    @Test
    void configurationCannotRaiseTheFrozenSourceResourceCeilings() {
        SourceProperties properties = new SourceProperties();
        properties.setFinalMaxBytes(2_147_483_649L);
        assertThrows(IllegalArgumentException.class, properties::validate);
        properties.setFinalMaxBytes(2_147_483_648L);
        properties.setHttpMs(30_001);
        assertThrows(IllegalArgumentException.class, properties::validate);
    }

    @Test
    void knownBilibiliPartCannotHideAConflictingCid() throws Exception {
        SourceHttp http = (uri, deadline) -> new SourceHttp.Reply(uri, 200,
                "{\"code\":0,\"data\":{\"bvid\":\"BV1xx411c7mD\",\"aid\":170001,\"pages\":[{\"page\":1,\"cid\":101}]}}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        JsonNode metadata = json.readTree("{\"id\":\"BV1xx411c7mD_p1\",\"cid\":202,\"webpage_url\":\"https://www.bilibili.com/video/BV1xx411c7mD?p=1\"}");
        SourceExecutor executor = new NeverRun() {
            @Override public JsonNode inspect(String url, Path target, Instant deadline) { return metadata; }
        };
        SourceException failure = assertThrows(SourceException.class, () -> new SourceService(new SourceProperties(), http, executor)
                .resolve("https://www.bilibili.com/video/av170001", directory, Instant.now().plusSeconds(30)));
        assertEquals("NOT_SINGLE_VIDEO", failure.reason());
    }

    @Test
    void shortLinkToAnotherPlatformIsRejectedWithoutInvokingDownloader() {
        SourceHttp http = (uri, deadline) -> new SourceHttp.Reply(java.net.URI.create("https://www.youtube.com/watch?v=BaW_jenozKc"), 200, new byte[0]);
        SourceException failure = assertThrows(SourceException.class, () -> new SourceService(new SourceProperties(), http, new NeverRun())
                .resolve("https://b23.tv/example", directory, Instant.now().plusSeconds(30)));
        assertEquals("INVALID_SHORT_LINK_TARGET", failure.reason());
    }

    @Test
    void expandedBilibiliShortLinkSelectsTheConfirmedDefaultFirstPart() throws Exception {
        java.util.List<String> requests = new java.util.ArrayList<>();
        SourceHttp http = (uri, deadline) -> {
            requests.add(uri.toString());
            if (uri.getHost().equals("b23.tv")) {
                return new SourceHttp.Reply(java.net.URI.create("https://www.bilibili.com/video/BV1xx411c7mD?t=7"), 200, new byte[0]);
            }
            assertEquals("https://api.bilibili.com/x/web-interface/view?bvid=BV1xx411c7mD", uri.toString());
            return new SourceHttp.Reply(uri, 200,
                    "{\"code\":0,\"data\":{\"bvid\":\"BV1xx411c7mD\",\"pages\":[{\"page\":1,\"cid\":101,\"part\":\"First part\",\"duration\":30},{\"page\":2,\"cid\":202}]}}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        };
        SourceExecutor tool = new NeverRun() {
            @Override public JsonNode inspect(String url, Path target, Instant deadline) {
                assertEquals("https://www.bilibili.com/video/BV1xx411c7mD?p=1", url);
                return json.createObjectNode().put("id", "BV1xx411c7mD_p1").put("cid", 101)
                        .put("webpage_url", url);
            }
        };
        ResolvedSource source = new SourceService(new SourceProperties(), http, tool).resolve(
                "https://b23.tv/controlled-example", directory, Instant.now().plusSeconds(30));
        assertEquals(java.util.List.of("https://b23.tv/controlled-example",
                "https://api.bilibili.com/x/web-interface/view?bvid=BV1xx411c7mD"), requests);
        assertEquals("BILIBILI", source.identity().sourceType());
        assertEquals("BV1xx411c7mD", source.identity().videoId());
        assertEquals(1, source.identity().part());
        assertEquals("101", source.identity().memberId());
        assertEquals("First part", source.identity().title());
        assertEquals("https://www.bilibili.com/video/BV1xx411c7mD?p=1", source.downloadUrl());
    }

    @Test
    void youtubeWatchAndShortsIgnoreListAndTimeForTheFullSelectedVideoDownload() throws Exception {
        Path file = Files.write(directory.resolve("video.mp4"), new byte[]{1, 2, 3});
        SourceExecutor tool = new NeverRun() {
            @Override public JsonNode inspect(String url, Path target, Instant deadline) {
                assertEquals("https://www.youtube.com/watch?v=BaW_jenozKc", url);
                return json.createObjectNode().put("id", "BaW_jenozKc").put("duration", 100.0);
            }
            @Override public ToolDownload download(String url, Path target, Instant deadline) {
                assertEquals("https://www.youtube.com/watch?v=BaW_jenozKc", url);
                return new ToolDownload(file, json.createObjectNode().put("id", "BaW_jenozKc"));
            }
        };
        SourceService service = new SourceService(new SourceProperties(), null, tool);
        for (String input : java.util.List.of(
                "https://www.youtube.com/watch?v=BaW_jenozKc&list=PLcontrolled&t=8&start=8&end=9",
                "https://www.youtube.com/shorts/BaW_jenozKc?list=PLcontrolled&t=8&start=8&end=9",
                "https://www.youtube.com/embed/BaW_jenozKc?start=8",
                "https://www.youtube.com/live/BaW_jenozKc?feature=share")) {
            ResolvedSource source = service.resolve(input, directory, Instant.now().plusSeconds(30));
            assertEquals("BaW_jenozKc", source.identity().videoId());
            assertEquals("BaW_jenozKc", source.identity().memberId());
            assertEquals(100.0, source.identity().durationSeconds());
            assertEquals(true, source.identity().inputRedacted());
            assertEquals(file, service.download(source, directory, Instant.now().plusSeconds(30)).file());
        }
    }

    @Test
    void channelAndCollectionInputsAreRejectedBeforeAnyToolRuns() {
        SourceService service = new SourceService(new SourceProperties(), null, new NeverRun());
        for (String input : java.util.List.of("https://www.youtube.com/@controlled-channel",
                "https://www.youtube.com/channel/UCcontrolled",
                "https://www.bilibili.com/medialist/play/123?business=space_series")) {
            SourceException failure = assertThrows(SourceException.class,
                    () -> service.resolve(input, directory, Instant.now().plusSeconds(30)), input);
            assertEquals("NOT_SINGLE_VIDEO", failure.reason(), input);
            assertEquals("INPUT", failure.stage(), input);
        }
    }

    @Test
    void anUnexpandedBilibiliShortLinkIsRejectedBeforeAnyToolRuns() {
        SourceHttp http = (uri, deadline) -> {
            assertEquals("https://b23.tv/unexpanded-example", uri.toString());
            return new SourceHttp.Reply(uri, 200, new byte[0]);
        };
        SourceException failure = assertThrows(SourceException.class,
                () -> new SourceService(new SourceProperties(), http, new NeverRun()).resolve(
                        "https://b23.tv/unexpanded-example", directory, Instant.now().plusSeconds(30)));
        assertEquals("INVALID_SHORT_LINK_TARGET", failure.reason());
        assertEquals("RESOLUTION", failure.stage());
    }

    @Test
    void aDownloadedFileCannotEscapeTheTaskDirectory() throws Exception {
        Path outside = Files.createTempFile("frameread-outside-", ".mp4");
        try {
            JsonNode metadata = json.readTree("{\"id\":\"BaW_jenozKc\"}");
            SourceExecutor executor = new NeverRun() {
                @Override public JsonNode inspect(String url, Path target, Instant deadline) { return metadata; }
                @Override public ToolDownload download(String url, Path target, Instant deadline) { return new ToolDownload(outside, metadata); }
            };
            Files.write(outside, new byte[]{1});
            SourceService service = new SourceService(new SourceProperties(), null, executor);
            ResolvedSource source = service.resolve("https://youtu.be/BaW_jenozKc", directory, Instant.now().plusSeconds(30));
            assertEquals("NOT_SINGLE_VIDEO", assertThrows(SourceException.class,
                    () -> service.download(source, directory, Instant.now().plusSeconds(30))).reason());
        } finally { Files.deleteIfExists(outside); }
    }

    private static class NeverRun implements SourceExecutor {
        @Override public JsonNode inspect(String url, Path directory, Instant deadline) { throw new AssertionError("工具不应启动"); }
        @Override public ToolDownload download(String url, Path directory, Instant deadline) { throw new AssertionError("工具不应启动"); }
        @Override public boolean executionSettled(Path directory) { return true; }
    }
}
