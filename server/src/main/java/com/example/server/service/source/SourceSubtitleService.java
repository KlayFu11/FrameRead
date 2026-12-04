package com.example.server.service.source;

import com.example.server.common.ErrorCode;
import com.example.server.config.SourceProperties;
import com.example.server.exception.SourceException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class SourceSubtitleService {
    private final SourceProperties properties;
    private final SourceExecutor executor;
    private final SourceHttp http;
    private final ObjectMapper json = new ObjectMapper();

    public SourceSubtitleService(SourceProperties properties, SourceExecutor executor, SourceHttp http) {
        properties.validate();
        this.properties = properties;
        this.executor = executor;
        this.http = http;
    }

    public List<SubtitleCandidate> list(SourceIdentity identity, Instant deadline) {
        if (identity == null || !("YOUTUBE".equals(identity.sourceType()) || "BILIBILI".equals(identity.sourceType()))) return List.of();
        checkDeadline(deadline);
        if ("BILIBILI".equals(identity.sourceType())) return bilibili(identity, earlier(deadline, Instant.now().plusSeconds(120)));
        Path directory;
        try {
            if (properties.getTaskVolumeMount() != null && !properties.getTaskVolumeMount().isBlank()) {
                Path root = Path.of(properties.getTaskVolumeMount(), "subtitles");
                Files.createDirectories(root);
                directory = Files.createTempDirectory(root, "frameread-subtitles-");
            } else {
                directory = Files.createTempDirectory("frameread-subtitles-");
            }
        } catch (IOException error) { throw failure("SOURCE_FETCH_UNAVAILABLE"); }
        try { return list(identity, directory, deadline); }
        finally {
            // 未确认容器结束时保留目录及容器标记，避免删除仍在使用的请求材料。
            if (executor.executionSettled(directory)) {
                try {
                    // 不传 FOLLOW_LINKS，符号链接按文件删除，不进入其目标。
                    Files.walkFileTree(directory, Set.of(), Integer.MAX_VALUE, new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                            Files.deleteIfExists(file);
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult postVisitDirectory(Path current, IOException error) throws IOException {
                            if (error != null) throw error;
                            Files.deleteIfExists(current);
                            return FileVisitResult.CONTINUE;
                        }
                    });
                } catch (IOException ignored) { /* 临时材料清理失败不改变已确认的字幕结果。 */ }
            }
        }
    }

    public List<SubtitleCandidate> list(SourceIdentity identity, Path directory, Instant deadline) {
        if (identity == null || !("YOUTUBE".equals(identity.sourceType()) || "BILIBILI".equals(identity.sourceType()))) return List.of();
        checkDeadline(deadline);
        deadline = earlier(deadline, Instant.now().plusSeconds(120));
        if ("BILIBILI".equals(identity.sourceType())) return bilibili(identity, deadline);
        if (identity.videoId() == null || !identity.videoId().matches("[A-Za-z0-9_-]{11}")
                || !identity.videoId().equals(identity.memberId())
                || !("https://www.youtube.com/watch?v=" + identity.videoId()).equals(identity.canonicalUrl())) throw failure("NOT_SINGLE_VIDEO");
        ensureDirectory(directory);
        JsonNode metadata = executor.inspectSubtitles(identity.canonicalUrl(), directory, deadline);
        checkDeadline(deadline);
        if (metadata == null || !metadata.isObject() || metadata.has("entries") || metadata.path("is_live").asBoolean()
                || !identity.videoId().equals(metadata.path("id").asText())) throw failure("NOT_SINGLE_VIDEO");
        try {
            if (json.writeValueAsBytes(metadata).length > properties.getMetadataMaxBytes()) throw failure("SUBTITLE_METADATA_TOO_LARGE");
        } catch (IOException error) { throw failure("SUBTITLE_METADATA_INVALID"); }
        List<SubtitleCandidate> candidates = new ArrayList<>();
        addTracks(candidates, metadata.path("subtitles"), "MANUAL");
        addTracks(candidates, metadata.path("automatic_captions"), "AUTO");
        return List.copyOf(candidates);
    }

    public SubtitleOriginal fetch(SubtitleCandidate candidate, Instant deadline) {
        checkDeadline(deadline);
        URI uri = candidate == null ? null : subtitleUri(candidate.privateUrl());
        if (uri == null) throw failure("SUBTITLE_FETCH_FAILED");
        Instant requestDeadline = earlier(deadline, Instant.now().plusSeconds(30));
        SourceHttp.Reply reply;
        try { reply = http.get(uri, requestDeadline, properties.getSubtitleMaxBytes()); }
        catch (SourceException error) {
            String reason = "SOURCE_RESPONSE_TOO_LARGE".equals(error.reason()) ? "SUBTITLE_TOO_LARGE" : error.reason();
            throw failure(reason);
        }
        checkDeadline(requestDeadline);
        if (reply.status() != 200) throw failure("SUBTITLE_HTTP_" + reply.status());
        if (reply.body() == null || reply.body().length == 0) throw failure("SUBTITLE_FETCH_FAILED");
        if (reply.body().length > properties.getSubtitleMaxBytes()) throw failure("SUBTITLE_TOO_LARGE");
        return new SubtitleOriginal(reply.body(), candidate.format());
    }

    public boolean executionSettled(Path directory) { return executor.executionSettled(directory); }

    private List<SubtitleCandidate> bilibili(SourceIdentity identity, Instant deadline) {
        if (identity.videoId() == null || !identity.videoId().matches("BV[0-9A-Za-z]{10}") || identity.memberId() == null
                || !identity.memberId().matches("[1-9][0-9]{0,19}") || identity.part() == null || identity.part() < 1) throw failure("NOT_SINGLE_VIDEO");
        JsonNode view = getJson(URI.create("https://api.bilibili.com/x/web-interface/view?bvid=" + identity.videoId()), deadline).path("data");
        JsonNode pages = view.path("pages");
        if (!identity.videoId().equals(view.path("bvid").asText()) || !pages.isArray() || pages.size() < identity.part()) throw failure("NOT_SINGLE_VIDEO");
        JsonNode selected = pages.get(identity.part() - 1);
        if (selected.path("page").asInt() != identity.part() || !identity.memberId().equals(selected.path("cid").asText())) throw failure("NOT_SINGLE_VIDEO");
        URI playerUri = URI.create("https://api.bilibili.com/x/player/wbi/v2?bvid=" + identity.videoId() + "&cid=" + identity.memberId());
        checkDeadline(deadline);
        JsonNode player = readJson(http.getBilibiliPlayer(playerUri, deadline), deadline)
                .path("data");
        if ((player.hasNonNull("cid") && !identity.memberId().equals(player.path("cid").asText()))
                || (player.hasNonNull("bvid") && !identity.videoId().equals(player.path("bvid").asText()))) throw failure("NOT_SINGLE_VIDEO");
        JsonNode tracks = player.path("subtitle").path("subtitles");
        if (!tracks.isArray()) return List.of();
        List<SubtitleCandidate> candidates = new ArrayList<>();
        for (JsonNode track : tracks) {
            String id = field(track, "id_str", 128);
            if (id == null && track.path("id").isIntegralNumber()) id = track.path("id").asText();
            String language = field(track, "lan", 64);
            URI uri = subtitleUri(field(track, "subtitle_url", 16384));
            if (id == null || uri == null) continue;
            // ai_status 是处理状态，不能据此声称字幕由人工制作。
            String type = language != null && language.startsWith("ai-") ? "AUTO" : "UNKNOWN";
            if ("AUTO".equals(type)) language = language.substring(3);
            candidates.add(new SubtitleCandidate(id, language, type, "json", uri));
        }
        return List.copyOf(candidates);
    }

    private JsonNode getJson(URI uri, Instant deadline) {
        checkDeadline(deadline);
        SourceHttp.Reply reply = http.get(uri, deadline, properties.getMetadataMaxBytes());
        return readJson(reply, deadline);
    }

    private JsonNode readJson(SourceHttp.Reply reply, Instant deadline) {
        checkDeadline(deadline);
        if (reply.status() != 200 || reply.body() == null || reply.body().length > properties.getMetadataMaxBytes()) throw failure("SUBTITLE_METADATA_INVALID");
        try {
            JsonNode body = json.readTree(reply.body());
            if (body == null || body.path("code").asInt(-1) != 0) throw failure("SUBTITLE_METADATA_INVALID");
            return body;
        } catch (IOException error) { throw failure("SUBTITLE_METADATA_INVALID"); }
    }

    private void addTracks(List<SubtitleCandidate> result, JsonNode tracks, String type) {
        if (!tracks.isObject()) return;
        Iterator<Map.Entry<String, JsonNode>> languages = tracks.fields();
        while (languages.hasNext()) {
            Map.Entry<String, JsonNode> entry = languages.next();
            if (entry.getKey().length() > 64 || !entry.getValue().isArray()) continue;
            Map<String, Integer> ordinals = new HashMap<>();
            for (JsonNode track : entry.getValue()) {
                String format = field(track, "ext", 16);
                URI uri = subtitleUri(field(track, "url", 16384));
                if (format == null || uri == null) continue;
                int ordinal = ordinals.merge(format, 1, Integer::sum) - 1;
                result.add(new SubtitleCandidate(type + ":" + entry.getKey() + ":" + format + ":" + ordinal,
                        entry.getKey(), type, format, uri));
            }
        }
    }

    private URI subtitleUri(String value) {
        if (value == null) return null;
        try {
            URI uri = URI.create(value.startsWith("//") ? "https:" + value : value);
            if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme())) || uri.getHost() == null || uri.getUserInfo() != null) return null;
            return uri;
        } catch (IllegalArgumentException failure) { return null; }
    }

    private String field(JsonNode node, String key, int maximum) {
        JsonNode value = node.get(key);
        return value != null && value.isTextual() && !value.asText().isBlank() && value.asText().length() <= maximum ? value.asText() : null;
    }

    private void ensureDirectory(Path directory) {
        if (directory == null || Files.isSymbolicLink(directory)) throw failure("SOURCE_FETCH_UNAVAILABLE");
        try {
            Files.createDirectories(directory);
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw failure("SOURCE_FETCH_UNAVAILABLE");
        } catch (IOException error) {
            throw failure("SOURCE_FETCH_UNAVAILABLE");
        }
    }

    private Instant earlier(Instant left, Instant right) { return left.isBefore(right) ? left : right; }
    private void checkDeadline(Instant deadline) { if (deadline == null || !Instant.now().isBefore(deadline)) throw failure("SOURCE_TIMEOUT"); }
    private SourceException failure(String reason) { return new SourceException(ErrorCode.SERVICE_UNAVAILABLE, reason, "SUBTITLE", "平台字幕当前不可用"); }
}
