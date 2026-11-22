package com.example.server.service;

import com.example.server.common.ErrorCode;
import com.example.server.config.UrlImportProperties;
import com.example.server.entity.MediaFile;
import com.example.server.exception.BusinessException;
import com.example.server.exception.SourceException;
import com.example.server.service.source.DownloadedSource;
import com.example.server.service.source.SourceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;

@Service
public class UrlImportService {
    private static final Logger log = LoggerFactory.getLogger(UrlImportService.class);
    private final SourceService source;
    private final UrlImportStore store;
    private final UrlImportObjectStore objects;
    private final UrlImportCleanupService cleanup;
    private final MediaService media;
    private final UrlImportProperties properties;
    private final ObjectMapper json;

    public UrlImportService(SourceService source, UrlImportStore store, UrlImportObjectStore objects,
                             UrlImportCleanupService cleanup, MediaService media,
                             UrlImportProperties properties, ObjectMapper json) {
        this.source = source; this.store = store; this.objects = objects; this.cleanup = cleanup;
        this.media = media; this.properties = properties; this.json = json;
    }

    public MediaFile ingest(String input, Long userId) {
        if (input == null || input.isBlank() || input.length() > 8192)
            throw new SourceException(ErrorCode.INVALID_ARGUMENT, "INVALID_SOURCE_URL", "INPUT", "视频链接不能为空且长度不能超过 8192 字符");
        UrlImportStore.Preparation operation;
        try { operation = store.begin(userId); }
        catch (BusinessException error) { throw error; }
        catch (RuntimeException error) {
            throw new SourceException(ErrorCode.SERVICE_UNAVAILABLE, "SOURCE_PERSISTENCE_FAILED", "PERSISTENCE",
                    "导入准备结果暂时无法确认，请先核对已有媒体", error);
        }
        Path directory = store.directory(operation);
        String stage = "RESOLUTION";
        try {
            Files.createDirectories(directory);
            Instant totalDeadline = Instant.ofEpochMilli(operation.deadline);
            Instant sourceDeadline = earlier(totalDeadline, Instant.now().plusMillis(properties.getSourceMs()));
            store.fetchStarted(operation.id);
            var resolved = source.resolve(input, directory, sourceDeadline);
            stage = "DOWNLOAD";
            DownloadedSource downloaded = source.download(resolved, directory, sourceDeadline);
            if (!source.executionSettled(directory)) throw new SourceException(ErrorCode.SERVICE_UNAVAILABLE,
                    "SOURCE_FETCH_UNAVAILABLE", "DOWNLOAD", "下载执行尚未确认退出");
            store.fetchStopped(operation.id);
            Path file = downloaded.file().toAbsolutePath().normalize();
            if (!file.startsWith(directory) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) ||
                    !file.toRealPath().startsWith(directory.toRealPath()))
                throw new SourceException(ErrorCode.SERVICE_UNAVAILABLE, "MEDIA_DOWNLOAD_FAILED", "DOWNLOAD", "下载未返回受控视频文件");
            long size = Files.size(file);
            if (size <= 0) throw new SourceException(ErrorCode.SERVICE_UNAVAILABLE, "MEDIA_DOWNLOAD_FAILED", "DOWNLOAD", "下载的视频为空");
            if (size > properties.getMaxVideoBytes()) throw new SourceException(ErrorCode.PAYLOAD_TOO_LARGE,
                    "MEDIA_TOO_LARGE", "DOWNLOAD", "视频超过允许大小");
            String filename = media.normalizeVideoFilename(file.getFileName().toString());
            stage = "PERSISTENCE";
            String identity = json.writeValueAsString(downloaded.identity());
            if (identity.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 16_384)
                throw new IllegalStateException("Safe source identity exceeds persistence limit");
            String[] digests = digests(file, totalDeadline);
            store.objectStarted(operation.id);
            String url;
            try {
                url = objects.put(operation.objectKey, file,
                        earlier(totalDeadline, Instant.now().plusMillis(properties.getObjectMs())),
                        () -> store.objectSettled(operation.id));
            } catch (Exception error) {
                try { store.objectUnknown(operation.id); }
                catch (RuntimeException recording) { error.addSuppressed(recording); }
                throw error;
            }
            MediaFile row = new MediaFile();
            row.setFilename(filename); row.setFilePath(url); row.setSourceType(downloaded.identity().sourceType());
            row.setSourceIdentity(identity); row.setSourceSha256(digests[0]); row.setContentHash(digests[1]);
            MediaFile published;
            try { published = store.publish(operation.id, row); }
            catch (RuntimeException uncertain) {
                // 先读绑定，再在准备锁外读媒体；DB 不可查时保持原异常及资源责任。
                UrlImportStore.Preparation recorded;
                try { recorded = store.read(operation.id); }
                catch (RuntimeException unavailable) { uncertain.addSuppressed(unavailable); throw uncertain; }
                if (recorded.mediaId == null) throw uncertain;
                published = media.requireOwnedMedia(recorded.mediaId, userId);
            }
            media.rememberContentHash(published.getId(), digests[1]);
            media.invalidateUserList(userId);
            return published;
        } catch (SourceException error) { throw error; }
        catch (org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException error) {
            throw new SourceException(ErrorCode.SERVICE_UNAVAILABLE, "SOURCE_PERSISTENCE_FAILED", "PERSISTENCE",
                    "导入保存状态暂时无法确认，请先核对已有媒体", error);
        }
        catch (java.util.NoSuchElementException | SecurityException error) { throw error; }
        catch (Exception error) {
            throw new SourceException(ErrorCode.SERVICE_UNAVAILABLE,
                    "PERSISTENCE".equals(stage) ? "SOURCE_PERSISTENCE_FAILED" :
                            "RESOLUTION".equals(stage) ? "SOURCE_RESOLUTION_FAILED" : "MEDIA_DOWNLOAD_FAILED",
                    stage, "PERSISTENCE".equals(stage) ? "媒体保存结果暂时无法确认，请先核对已有媒体" : "来源获取失败", error);
        } finally {
            try {
                if (source.executionSettled(directory)) store.fetchStopped(operation.id);
                store.close(operation.id);
                cleanup.cleanupNow(operation.id);
            } catch (RuntimeException recovery) {
                log.warn("url_import_recovery_pending id={} type={}", operation.id, recovery.getClass().getSimpleName());
            }
        }
    }

    private static Instant earlier(Instant left, Instant right) { return left.isBefore(right) ? left : right; }

    private static String[] digests(Path file, Instant deadline) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256"), md5 = MessageDigest.getInstance("MD5");
        byte[] buffer = new byte[65_536];
        try (InputStream input = Files.newInputStream(file)) {
            for (int size; (size = input.read(buffer)) != -1;) {
                if (!Instant.now().isBefore(deadline)) throw new IOException("Import total deadline exceeded while hashing");
                sha.update(buffer, 0, size); md5.update(buffer, 0, size);
            }
        }
        return new String[]{HexFormat.of().formatHex(sha.digest()), HexFormat.of().formatHex(md5.digest())};
    }
}
