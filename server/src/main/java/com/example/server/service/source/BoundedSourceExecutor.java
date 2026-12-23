package com.example.server.service.source;

import com.example.server.common.ErrorCode;
import com.example.server.config.SourceProperties;
import com.example.server.exception.SourceException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Component
public class BoundedSourceExecutor implements SourceExecutor {
    private final SourceProperties properties;
    private final ObjectMapper json = new ObjectMapper();

    public BoundedSourceExecutor(SourceProperties properties) { this.properties = properties; }

    @Override
    public JsonNode inspect(String url, Path directory, Instant deadline) { return execute("inspect", url, directory, deadline).path("metadata"); }

    @Override
    public JsonNode inspectSubtitles(String url, Path directory, Instant deadline) { return execute("inspect-subtitles", url, directory, deadline).path("metadata"); }

    @Override
    public ToolDownload download(String url, Path directory, Instant deadline) {
        JsonNode result = execute("download", url, directory, deadline);
        String filename = result.path("file").asText();
        if (!filename.matches("video\\.(mp4|mov|mkv|avi|webm|m4v)")) throw failure("MEDIA_DOWNLOAD_FAILED", "DOWNLOAD", "下载结果缺少受控文件");
        return new ToolDownload(directory.resolve(filename), result.path("metadata"));
    }

    @Override
    public boolean executionSettled(Path directory) {
        return executionSettled(directory, Instant.now().plusSeconds(5));
    }

    private boolean executionSettled(Path directory, Instant deadline) {
        Path marker = directory.resolve("executor-container");
        if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) return true;
        try {
            String name = readSmall(marker, 128).strip();
            if (!name.matches("frameread-source-[a-f0-9-]{36}")) return false;
            CommandResult result = command(List.of(properties.getDockerExecutable(), "inspect", "--format", "{{.State.Running}}", name), deadline);
            if (result.exitCode == 0) return result.output.strip().equals("false");
            // 只用成功的精确容器清单确认不存在，不能把 daemon 故障当成进程已退出。
            CommandResult absent = command(List.of(properties.getDockerExecutable(), "container", "ls", "--all", "--filter",
                    "name=^/" + name + "$", "--format", "{{.ID}}"), deadline);
            return absent.exitCode == 0 && absent.output.isBlank();
        } catch (IOException | SourceException failure) { return false; }
    }

    private JsonNode execute(String mode, String url, Path directory, Instant deadline) {
        String stage = mode.equals("download") ? "DOWNLOAD" : "RESOLUTION";
        if (properties.getRuntimeImage() == null || properties.getRuntimeImage().isBlank()) throw unavailable(stage);
        String name = "frameread-source-" + UUID.randomUUID();
        boolean creationAttempted = false;
        boolean settled = false;
        try {
            Path real = directory.toRealPath();
            if (!Files.isDirectory(real) || real.toString().contains(",") || Files.isSymbolicLink(directory)) throw unavailable(stage);
            if (!executionSettled(real)) throw unavailable(stage);
            // 请求材料只存在本操作目录，Docker 的参数不携带原始签名 URL。
            Map<String, Object> request = Map.ofEntries(Map.entry("mode", mode), Map.entry("url", url),
                    Map.entry("deadline", deadline.toEpochMilli()), Map.entry("finalMaxBytes", properties.getFinalMaxBytes()),
                    Map.entry("taskMaxBytes", properties.getTaskMaxBytes()), Map.entry("metadataMaxBytes", properties.getMetadataMaxBytes()),
                    Map.entry("logMaxBytes", properties.getLogMaxBytes()), Map.entry("httpSeconds", properties.getHttpMs() / 1000.0),
                    Map.entry("attempts", properties.getHttpAttempts()), Map.entry("deniedNetworks", properties.getDeniedNetworks()),
                    Map.entry("dnsServers", properties.getDnsServers()));
            Path requestPath = real.resolve("source-request.json");
            Files.write(requestPath, json.writeValueAsBytes(request), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            Files.deleteIfExists(real.resolve("source-result.json"));
            List<String> create = new ArrayList<>(List.of(properties.getDockerExecutable(), "create", "--name", name,
                    "--read-only", "--cap-drop", "ALL", "--cap-add", "NET_ADMIN", "--cap-add", "SYS_ADMIN",
                    "--cap-add", "SETUID", "--cap-add", "SETGID", "--cap-add", "CHOWN", "--cap-add", "DAC_OVERRIDE",
                    "--cap-add", "KILL", "--cap-add", "SYS_PTRACE",
                    "--security-opt", "seccomp=unconfined", "--security-opt", "apparmor=unconfined", "--pids-limit", "64", "--memory", "6g", "--cpus", "2",
                    "--tmpfs", "/run:rw,nosuid,nodev,size=16m", "--tmpfs", "/tmp:rw,nosuid,nodev,size=16m",
                    "--tmpfs", "/etc/netns:rw,nosuid,nodev,size=1m",
                    "--tmpfs", "/work:rw,nosuid,nodev,size=" + (properties.getTaskMaxBytes() - properties.getFinalMaxBytes() - 16_777_216L),
                    "--mount", taskMount(real, stage), properties.getRuntimeImage()));
            Files.writeString(real.resolve("executor-container"), name, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            creationAttempted = true;
            CommandResult creation = command(create, earlier(deadline, Instant.now().plusSeconds(20)));
            if (creation.exitCode != 0) throw unavailable(stage);
            CommandResult run = command(List.of(properties.getDockerExecutable(), "start", "--attach", name), deadline);
            settled = executionSettled(real);
            if (!settled) throw unavailable(stage);
            Path resultPath = real.resolve("source-result.json");
            if (!Files.isRegularFile(resultPath, LinkOption.NOFOLLOW_LINKS)) throw unavailable(stage);
            JsonNode result = json.readTree(readSmall(resultPath, properties.getMetadataMaxBytes()));
            if (!result.path("ok").asBoolean(false)) {
                String reason = result.path("reason").asText();
                if (reason.equals("PLATFORM_ACCESS_RESTRICTED")) throw new SourceException(ErrorCode.UNPROCESSABLE, reason, stage, "平台明确限制访问此视频");
                if (reason.equals("UNSUPPORTED_SOURCE")) throw new SourceException(ErrorCode.UNPROCESSABLE, reason, stage, "当前工具明确不支持此来源");
                if (reason.equals("NOT_SINGLE_VIDEO")) throw new SourceException(ErrorCode.INVALID_ARGUMENT, reason, stage, "来源不能确认一个完整视频成员");
                if (reason.equals("MEDIA_TOO_LARGE")) throw new SourceException(ErrorCode.PAYLOAD_TOO_LARGE, reason, stage, "视频超过允许大小");
                if (reason.equals("UNSUPPORTED_MEDIA_FORMAT")) throw new SourceException(ErrorCode.UNSUPPORTED_MEDIA_TYPE, reason, stage, "下载结果不是受支持的视频格式");
                if (reason.equals("SOURCE_TIMEOUT")) throw failure(reason, stage, "来源获取已到期限");
                if (reason.equals("SOURCE_FETCH_UNAVAILABLE")) throw unavailable(stage);
                throw failure(mode.equals("download") ? "MEDIA_DOWNLOAD_FAILED" : "SOURCE_RESOLUTION_FAILED", stage, "来源获取暂时失败");
            }
            if (run.exitCode != 0 || !result.path("boundary").asText().equals("netns-nftables-v1")) throw unavailable(stage);
            return result;
        } catch (IOException failure) {
            throw new SourceException(ErrorCode.SERVICE_UNAVAILABLE, "SOURCE_FETCH_UNAVAILABLE", stage, "受限来源获取入口不可用", failure);
        } catch (SourceException failure) {
            if (!Instant.now().isBefore(deadline)) throw failure("SOURCE_TIMEOUT", stage, "来源获取已到期限");
            if (!failure.stage().equals(stage)) throw new SourceException(failure.errorCode(), failure.reason(), stage, failure.getMessage(), failure);
            throw failure;
        } finally {
            Instant cleanupDeadline = Instant.now().plusSeconds(10);
            if (creationAttempted && !settled) {
                try {
                    // create/start 确认丢失时仍按精确名称回收，不能因命令超时忽略已创建的容器。
                    command(List.of(properties.getDockerExecutable(), "rm", "--force", name), cleanupDeadline);
                    settled = executionSettled(directory, cleanupDeadline);
                } catch (SourceException ignored) { /* 未确认退出的容器名留给持久恢复，不能冒称已结算。 */ }
            }
            if (settled) {
                try {
                    CommandResult removed = command(List.of(properties.getDockerExecutable(), "rm", name), cleanupDeadline);
                    if (removed.exitCode == 0) Files.deleteIfExists(directory.resolve("executor-container"));
                } catch (IOException | SourceException ignored) { /* 已停止的容器不再运行，残余引用保留供维护核对。 */ }
            }
        }
    }

    /** 容器化部署时通过 Named Volume 子路径共享任务目录，兼容 Windows/macOS/Linux 并保留 POSIX 权限语义。 */
    String taskMount(Path real, String stage) throws IOException {
        String volume = properties.getTaskVolume();
        if (volume == null || volume.isBlank()) {
            return "type=bind,source=" + real + ",target=/task";
        }
        String mount = properties.getTaskVolumeMount();
        if (mount == null || mount.isBlank() || !volume.trim().matches("[A-Za-z0-9][A-Za-z0-9_.-]*")) {
            throw unavailable(stage);
        }
        Path mountRoot = Path.of(mount).toRealPath();
        if (!real.startsWith(mountRoot) || real.equals(mountRoot)) {
            throw unavailable(stage);
        }
        String subpath = mountRoot.relativize(real).toString().replace('\\', '/');
        if (subpath.isBlank() || subpath.startsWith("/") || subpath.contains("..") || subpath.contains(",")) {
            throw unavailable(stage);
        }
        return "type=volume,source=" + volume.trim() + ",target=/task,volume-subpath=" + subpath;
    }

    private String readSmall(Path path, int maximum) throws IOException {
        if (Files.isSymbolicLink(path) || Files.size(path) > maximum) throw new IOException("Bounded source output exceeded");
        try (InputStream input = Files.newInputStream(path)) {
            byte[] bytes = input.readNBytes(maximum + 1);
            if (bytes.length > maximum) throw new IOException("Bounded source output exceeded");
            return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    private CommandResult command(List<String> arguments, Instant deadline) {
        Process process = null;
        try {
            long millis = Duration.between(Instant.now(), deadline).toMillis();
            if (millis <= 0) throw failure("SOURCE_TIMEOUT", "DOWNLOAD", "来源获取已到期限");
            ProcessBuilder builder = new ProcessBuilder(arguments).redirectErrorStream(true);
            builder.environment().keySet().removeIf(key -> !key.equalsIgnoreCase("PATH") && !key.equalsIgnoreCase("SystemRoot") &&
                    !key.equalsIgnoreCase("WINDIR") && !key.equalsIgnoreCase("USERPROFILE") && !key.equalsIgnoreCase("HOME") &&
                    !key.equalsIgnoreCase("APPDATA") && !key.equalsIgnoreCase("LOCALAPPDATA") &&
                    !key.equalsIgnoreCase("TEMP") && !key.equalsIgnoreCase("TMP") &&
                    !key.equalsIgnoreCase("DOCKER_HOST") && !key.equalsIgnoreCase("DOCKER_CONTEXT") && !key.equalsIgnoreCase("DOCKER_CONFIG"));
            process = builder.start();
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            try (InputStream input = process.getInputStream()) {
                byte[] block = new byte[4096];
                while (true) {
                    while (input.available() > 0) {
                        int count = input.read(block, 0, Math.min(block.length, input.available()));
                        if (count < 0) break;
                        if (output.size() + count > properties.getLogMaxBytes()) throw new IOException("Bounded command output exceeded");
                        output.write(block, 0, count);
                    }
                    if (!process.isAlive()) break;
                    long remaining = Duration.between(Instant.now(), deadline).toMillis();
                    if (remaining <= 0) throw failure("SOURCE_TIMEOUT", "DOWNLOAD", "来源获取已到期限");
                    process.waitFor(Math.min(remaining, 50), TimeUnit.MILLISECONDS);
                }
            }
            return new CommandResult(process.exitValue(), output.toString(java.nio.charset.StandardCharsets.UTF_8));
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw unavailable("DOWNLOAD");
        } catch (IOException failure) {
            throw new SourceException(ErrorCode.SERVICE_UNAVAILABLE, "SOURCE_FETCH_UNAVAILABLE", "DOWNLOAD", "受限来源获取入口不可用", failure);
        } finally { if (process != null && process.isAlive()) process.destroyForcibly(); }
    }

    private Instant earlier(Instant left, Instant right) { return left.isBefore(right) ? left : right; }
    private SourceException unavailable(String stage) { return failure("SOURCE_FETCH_UNAVAILABLE", stage, "受限来源获取入口不可用"); }
    private SourceException failure(String reason, String stage, String message) { return new SourceException(ErrorCode.SERVICE_UNAVAILABLE, reason, stage, message); }
    private record CommandResult(int exitCode, String output) { }
}
