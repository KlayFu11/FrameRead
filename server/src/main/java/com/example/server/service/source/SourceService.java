package com.example.server.service.source;

import com.example.server.common.ErrorCode;
import com.example.server.config.SourceProperties;
import com.example.server.exception.SourceException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class SourceService {
    private static final Pattern BILIBILI = Pattern.compile("^/(?:zh-Hans/)?video/(BV[0-9A-Za-z]{10}|av[1-9][0-9]*)(?:/)?$");
    private static final Pattern YOUTUBE_ID = Pattern.compile("[A-Za-z0-9_-]{11}");
    private final SourceProperties properties;
    private final SourceNetworkPolicy policy;
    private final SourceHttp http;
    private final SourceExecutor executor;
    private final ObjectMapper json = new ObjectMapper();

    public SourceService(SourceProperties properties, SourceHttp http, SourceExecutor executor) {
        properties.validate();
        this.properties = properties;
        this.policy = new SourceNetworkPolicy(properties);
        this.http = http;
        this.executor = executor;
    }

    public ResolvedSource resolve(String input, Path directory, Instant absoluteDeadline) {
        URI uri = policy.parse(input);
        Instant sourceDeadline = earlier(absoluteDeadline, Instant.now().plusMillis(properties.getSourceMs()));
        Instant deadline = earlier(sourceDeadline, Instant.now().plusMillis(properties.getResolutionMs()));
        checkDeadline(deadline, "RESOLUTION");
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (host.equals("b23.tv") || host.equals("www.b23.tv")) {
            uri = http.get(uri, deadline).finalUri();
            if (!isBilibili(uri.getHost())) throw failure("INVALID_SHORT_LINK_TARGET", "RESOLUTION", "短链未指向 Bilibili 单视频");
        }
        if (isBilibili(uri.getHost())) return bilibili(uri, input, directory, deadline, sourceDeadline);
        if (isYoutube(uri.getHost())) return youtube(uri, input, directory, deadline, sourceDeadline);
        String safe = safeGeneric(uri);
        JsonNode metadata = single(executor.inspect(withoutFragment(uri), directory, deadline), "RESOLUTION");
        checkDeadline(deadline, "RESOLUTION");
        String id = text(metadata, "id", 128);
        if (id == null) throw unavailableMember("RESOLUTION");
        SourceIdentity identity = new SourceIdentity("GENERIC", safe, null, null, null, null,
                text(metadata, "title", 512), duration(metadata.get("duration")), safe, !input.equals(safe));
        return new ResolvedSource(identity, withoutFragment(uri), id, sourceDeadline);
    }

    public DownloadedSource download(ResolvedSource source, Path directory, Instant absoluteDeadline) {
        Instant deadline = earlier(absoluteDeadline, source.sourceDeadline());
        checkDeadline(deadline, "DOWNLOAD");
        SourceExecutor.ToolDownload downloaded = executor.download(source.downloadUrl(), directory, deadline);
        verify(source.identity(), single(downloaded.metadata(), "DOWNLOAD"), source.downloadId(), "DOWNLOAD");
        try {
            Path realDirectory = directory.toRealPath();
            Path file = downloaded.file();
            if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !file.toRealPath().startsWith(realDirectory)) throw unavailableMember("DOWNLOAD");
            long size = Files.size(file);
            if (size <= 0) throw unavailableMember("DOWNLOAD");
            if (size > properties.getFinalMaxBytes()) throw new SourceException(ErrorCode.PAYLOAD_TOO_LARGE, "MEDIA_TOO_LARGE", "DOWNLOAD", "视频超过允许大小");
            String filename = file.getFileName().toString().toLowerCase(Locale.ROOT);
            if (!filename.matches(".+\\.(mp4|mov|mkv|avi|webm|m4v)$")) throw new SourceException(ErrorCode.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_FORMAT", "DOWNLOAD", "下载结果不是受支持的视频格式");
            checkDeadline(deadline, "DOWNLOAD");
            return new DownloadedSource(source.identity(), file);
        } catch (IOException failure) {
            throw new SourceException(ErrorCode.SERVICE_UNAVAILABLE, "MEDIA_DOWNLOAD_FAILED", "DOWNLOAD", "下载结果暂时无法读取", failure);
        }
    }

    public boolean executionSettled(Path directory) { return executor.executionSettled(directory); }

    private ResolvedSource youtube(URI uri, String input, Path directory, Instant deadline, Instant sourceDeadline) {
        String path = uri.getPath();
        String id;
        if (uri.getHost().equalsIgnoreCase("youtu.be")) id = stripTrailingSlash(path.startsWith("/") ? path.substring(1) : "");
        else if (path.equals("/watch")) id = query(uri).get("v");
        else if (path.startsWith("/shorts/")) id = stripTrailingSlash(path.substring(8));
        else if (path.startsWith("/embed/")) id = stripTrailingSlash(path.substring(7));
        else if (path.startsWith("/live/")) id = stripTrailingSlash(path.substring(6));
        else throw failure("NOT_SINGLE_VIDEO", "INPUT", "链接必须明确选择一个视频");
        if (id == null || !YOUTUBE_ID.matcher(id).matches()) throw failure("NOT_SINGLE_VIDEO", "INPUT", "链接必须明确选择一个视频");
        String canonical = "https://www.youtube.com/watch?v=" + id;
        JsonNode metadata = single(executor.inspect(canonical, directory, deadline), "RESOLUTION");
        checkDeadline(deadline, "RESOLUTION");
        SourceIdentity identity = new SourceIdentity("YOUTUBE", canonical, "YOUTUBE", id, null, id,
                text(metadata, "title", 512), duration(metadata.get("duration")), canonical, !input.equals(canonical));
        verify(identity, metadata, id, "RESOLUTION");
        return new ResolvedSource(identity, canonical, id, sourceDeadline);
    }

    private static String stripTrailingSlash(String value) {
        return value != null && value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    private ResolvedSource bilibili(URI uri, String input, Path directory, Instant deadline, Instant sourceDeadline) {
        Matcher matcher = BILIBILI.matcher(uri.getPath());
        if (!matcher.matches()) throw failure("NOT_SINGLE_VIDEO", "INPUT", "链接必须明确选择一个 Bilibili 视频");
        String selected = matcher.group(1);
        int part;
        try {
            String value = query(uri).getOrDefault("p", "1");
            if (!value.matches("[1-9][0-9]*")) throw new NumberFormatException();
            part = Integer.parseInt(value);
        } catch (NumberFormatException failure) { throw failure("NOT_SINGLE_VIDEO", "INPUT", "分 P 必须为可确认的正整数"); }
        String key = selected.startsWith("BV") ? "bvid=" + selected : "aid=" + selected.substring(2);
        SourceHttp.Reply reply = http.get(URI.create("https://api.bilibili.com/x/web-interface/view?" + key), deadline);
        if (reply.status() == 401 || reply.status() == 403 || reply.status() == 412 || reply.status() == 429) throw restricted();
        if (reply.status() != 200) throw resolutionFailure();
        JsonNode body;
        try { body = json.readTree(reply.body()); }
        catch (IOException failure) { throw resolutionFailure(); }
        if (body.path("code").asInt(Integer.MIN_VALUE) != 0) {
            int code = body.path("code").asInt();
            if (code == -101 || code == -403 || code == -412) throw restricted();
            throw resolutionFailure();
        }
        JsonNode data = body.path("data");
        String bvid = text(data, "bvid", 128);
        JsonNode pages = data.path("pages");
        if (bvid == null || !bvid.matches("BV[0-9A-Za-z]{10}") || !pages.isArray() || pages.size() < part) throw failure("NOT_SINGLE_VIDEO", "RESOLUTION", "未找到所选视频成员");
        if (selected.startsWith("BV") && !selected.equals(bvid)) throw unavailableMember("RESOLUTION");
        if (selected.startsWith("av") && !selected.substring(2).equals(data.path("aid").asText())) throw unavailableMember("RESOLUTION");
        JsonNode page = pages.get(part - 1);
        String cid = page.path("cid").asText();
        if (page.path("page").asInt() != part || !cid.matches("[1-9][0-9]{0,19}")) throw unavailableMember("RESOLUTION");
        String canonical = "https://www.bilibili.com/video/" + bvid + "?p=" + part;
        SourceIdentity identity = new SourceIdentity("BILIBILI", canonical, "BILIBILI", bvid, part, cid,
                text(page, "part", 512) != null ? text(page, "part", 512) : text(data, "title", 512), duration(page.get("duration")), canonical, !input.equals(canonical));
        JsonNode metadata = single(executor.inspect(canonical, directory, deadline), "RESOLUTION");
        checkDeadline(deadline, "RESOLUTION");
        String toolId = text(metadata, "id", 128);
        verify(identity, metadata, toolId, "RESOLUTION");
        return new ResolvedSource(identity, canonical, toolId, sourceDeadline);
    }

    private void verify(SourceIdentity identity, JsonNode metadata, String expectedId, String stage) {
        String actualId = text(metadata, "id", 128);
        if (actualId == null || expectedId == null || !expectedId.equals(actualId)) throw unavailableMember(stage);
        if ("YOUTUBE".equals(identity.sourceType()) && !identity.videoId().equals(actualId)) throw unavailableMember(stage);
        if ("BILIBILI".equals(identity.sourceType())) {
            if (metadata.hasNonNull("cid") && !identity.memberId().equals(metadata.path("cid").asText())) throw unavailableMember(stage);
            // 固定工具版本的 BVID_pN 是可核对成员，Java 已独立确认该 P 的 cid。
            boolean cidMatches = identity.memberId().equals(metadata.path("cid").asText()) ||
                    actualId.equals(identity.memberId()) || actualId.equals(identity.videoId() + "_" + identity.memberId()) ||
                    actualId.equals(identity.videoId() + "_p" + identity.part());
            String webpage = metadata.path("webpage_url").asText("");
            URI downloadedUri;
            try { downloadedUri = URI.create(webpage); }
            catch (IllegalArgumentException failure) { throw unavailableMember(stage); }
            if (!cidMatches || !isBilibili(downloadedUri.getHost()) || !("/video/" + identity.videoId()).equals(downloadedUri.getPath() == null ? null : downloadedUri.getPath().replaceFirst("/$", "")) ||
                    !String.valueOf(identity.part()).equals(query(downloadedUri).getOrDefault("p", "1"))) throw unavailableMember(stage);
        }
    }

    private JsonNode single(JsonNode metadata, String stage) {
        if (metadata == null || !metadata.isObject() || metadata.has("entries") ||
                metadata.path("_type").asText("").equals("playlist") || metadata.path("_type").asText("").equals("multi_video") ||
                metadata.path("is_live").asBoolean(false)) throw failure("NOT_SINGLE_VIDEO", stage, "来源不能确认一个完整视频成员");
        return metadata;
    }

    private Map<String, String> query(URI uri) {
        Map<String, String> result = new LinkedHashMap<>();
        if (uri.getRawQuery() == null) return result;
        try {
            for (String pair : uri.getRawQuery().split("&")) {
                String[] parts = pair.split("=", 2);
                String key = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
                String value = parts.length == 2 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "";
                if (result.putIfAbsent(key, value) != null && (key.equals("p") || key.equals("v"))) throw failure("NOT_SINGLE_VIDEO", "INPUT", "链接包含冲突的视频成员");
            }
            return result;
        } catch (IllegalArgumentException failure) { throw failure("INVALID_SOURCE_URL", "INPUT", "链接参数不合法"); }
    }

    private String safeGeneric(URI uri) { return uri.getScheme().toLowerCase(Locale.ROOT) + "://" + uri.getRawAuthority(); }
    private String withoutFragment(URI uri) { String value = uri.toString(); int index = value.indexOf('#'); return index < 0 ? value : value.substring(0, index); }
    private boolean isBilibili(String host) { return host != null && (host.equalsIgnoreCase("bilibili.com") || host.equalsIgnoreCase("www.bilibili.com") || host.equalsIgnoreCase("m.bilibili.com")); }
    private boolean isYoutube(String host) { return host != null && (host.equalsIgnoreCase("youtube.com") || host.equalsIgnoreCase("www.youtube.com") || host.equalsIgnoreCase("m.youtube.com") || host.equalsIgnoreCase("youtu.be")); }
    private String text(JsonNode node, String field, int maximum) { JsonNode value = node.get(field); if (value == null || !value.isTextual()) return null; String text = value.asText().strip(); return text.isEmpty() || text.length() > maximum ? null : text; }
    private Double duration(JsonNode value) { if (value == null || !value.isNumber()) return null; double number = value.asDouble(); return Double.isFinite(number) && number >= 0 ? number : null; }
    private Instant earlier(Instant left, Instant right) { return left.isBefore(right) ? left : right; }
    private void checkDeadline(Instant deadline, String stage) { if (!Instant.now().isBefore(deadline)) throw new SourceException(ErrorCode.SERVICE_UNAVAILABLE, "SOURCE_TIMEOUT", stage, "来源获取已到期限"); }
    private SourceException failure(String reason, String stage, String message) { return new SourceException(ErrorCode.INVALID_ARGUMENT, reason, stage, message); }
    private SourceException resolutionFailure() { return new SourceException(ErrorCode.SERVICE_UNAVAILABLE, "SOURCE_RESOLUTION_FAILED", "RESOLUTION", "来源解析暂时失败"); }
    private SourceException unavailableMember(String stage) { return failure("NOT_SINGLE_VIDEO", stage, "无法确认下载结果属于选定视频成员"); }
    private SourceException restricted() { return new SourceException(ErrorCode.UNPROCESSABLE, "PLATFORM_ACCESS_RESTRICTED", "RESOLUTION", "平台明确限制访问此视频"); }
}
