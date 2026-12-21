package com.example.server.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.mapper.AgentCheckpointMapper;
import com.example.server.dto.MediaCleanupResource;
import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoEvidenceHit;
import com.example.server.utils.MinioUtils;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.example.server.config.DatabaseClockConfig.DEFAULT_CLOCK;

@Service
public class MediaService {

    private static final Logger log = LoggerFactory.getLogger(MediaService.class);

    private final MediaFileMapper mediaFileMapper;
    private final StringRedisTemplate redisTemplate;
    private final MinioUtils minioUtils;
    private final ObjectMapper objectMapper;
    private final MediaLifecycleService lifecycle;
    private final MediaCleanupService cleanup;
    private final AgentCheckpointMapper checkpointMapper;
    private final TaskEventService taskEvents;
    private final Clock clock;
    private ReuseCandidateService reuseCandidates;

    /** 复用提示随删除失效；测试装配可以省略。 */
    @Autowired(required = false)
    void setReuseCandidates(ReuseCandidateService reuseCandidates) {
        this.reuseCandidates = reuseCandidates;
    }

    private static final String MEDIA_MD5_KEY_PREFIX = "media:md5:";
    private static final Set<String> VIDEO_SUFFIXES = Set.of(
            ".mp4", ".mov", ".mkv", ".avi", ".webm", ".m4v");

    public MediaService(MediaFileMapper mediaFileMapper,
                        StringRedisTemplate redisTemplate,
                        MinioUtils minioUtils,
                        ObjectMapper objectMapper,
                        MediaLifecycleService lifecycle,
                        MediaCleanupService cleanup,
                        AgentCheckpointMapper checkpointMapper,
                        TaskEventService taskEvents) {
        this(mediaFileMapper, redisTemplate, minioUtils, objectMapper, lifecycle, cleanup, checkpointMapper,
                taskEvents, DEFAULT_CLOCK);
    }

    @Autowired
    public MediaService(MediaFileMapper mediaFileMapper,
                        StringRedisTemplate redisTemplate,
                        MinioUtils minioUtils,
                        ObjectMapper objectMapper,
                        MediaLifecycleService lifecycle,
                        MediaCleanupService cleanup,
                        AgentCheckpointMapper checkpointMapper,
                        TaskEventService taskEvents,
                        Clock clock) {
        this.clock = clock;
        this.mediaFileMapper = mediaFileMapper;
        this.redisTemplate = redisTemplate;
        this.minioUtils = minioUtils;
        this.objectMapper = objectMapper;
        this.lifecycle = lifecycle;
        this.cleanup = cleanup;
        this.checkpointMapper = checkpointMapper;
        this.taskEvents = taskEvents;
    }

    public String calculateMd5(MultipartFile file) throws IOException {
        try (InputStream inputStream = file.getInputStream()) {
            return calculateMd5(inputStream);
        }
    }

    /** 公开引用只包含媒体和不透明帧标识，实际对象位置始终留在服务端。 */
    public List<String> evidenceFrameReferences(Long mediaId, VideoContext context, long startMs, long endMs) {
        lifecycle.requireActive(mediaId);
        return frameReferences(mediaId, context, startMs, endMs);
    }

    public List<VideoEvidenceHit> attachEvidenceFrames(Long mediaId, VideoContext context, List<VideoEvidenceHit> hits) {
        lifecycle.requireActive(mediaId);
        return hits.stream().map(hit -> new VideoEvidenceHit(hit.startMs(), hit.endMs(), hit.source(),
                hit.snippet(), hit.transcript(), hit.ocrTexts(), hit.precision(),
                frameReferences(mediaId, context, hit.startMs(), hit.endMs()), hit.evidenceId())).toList();
    }

    private List<String> frameReferences(Long mediaId, VideoContext context, long startMs, long endMs) {
        return context.segments().stream()
                .filter(segment -> segment.startMs() >= startMs
                        && (endMs == startMs ? segment.startMs() == startMs : segment.startMs() < endMs))
                .flatMap(segment -> segment.evidenceFrames().stream())
                .filter(frame -> ownedFrame(mediaId, frame)).distinct()
                .map(frame -> "/analysis/evidence-frame?id=" + mediaId + "&frame=" + frameId(frame)).toList();
    }

    public byte[] readEvidenceFrame(Long mediaId, VideoContext context, String reference) {
        if (reference == null || !reference.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("帧标识无效");
        lifecycle.requireActive(mediaId);
        String frame = context.segments().stream().flatMap(segment -> segment.evidenceFrames().stream())
                .filter(value -> ownedFrame(mediaId, value) && reference.equals(frameId(value)))
                .findFirst().orElseThrow(() -> new java.util.NoSuchElementException("帧不存在"));
        var bytes = new java.io.ByteArrayOutputStream() {
            private void capacity(int length) throws IOException {
                if ((long) count + length > 32L * 1024 * 1024) throw new IOException("帧超过读取上限");
            }
            @Override public synchronized void write(byte[] value, int offset, int length) {
                try { capacity(length); } catch (IOException error) { throw new IllegalStateException(error); }
                super.write(value, offset, length);
            }
            @Override public synchronized void write(int value) {
                try { capacity(1); } catch (IOException error) { throw new IllegalStateException(error); }
                super.write(value);
            }
        };
        minioUtils.copyManagedFileTo(frame, bytes);
        lifecycle.requireActive(mediaId);
        return bytes.toByteArray();
    }

    private boolean ownedFrame(Long mediaId, String frame) {
        return frame != null && minioUtils.isEvidenceFrame(frame)
                && minioUtils.isManagedFile(frame, "media/" + mediaId + "/evidence-frames");
    }

    private String frameId(String frame) {
        return FixedMaterialFingerprint.sha256(frame.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public String calculateMd5(File file) throws IOException {
        try (InputStream inputStream = Files.newInputStream(file.toPath())) {
            return calculateMd5(inputStream);
        }
    }

    public void rememberContentHash(Long mediaId, String md5) {
        if (mediaId == null || md5 == null || md5.isBlank()) return;
        try {
            lifecycle.writeRuntimeProjection(mediaId,
                    () -> redisTemplate.opsForValue().set(MEDIA_MD5_KEY_PREFIX + mediaId, md5));
        } catch (RuntimeException e) {
            log.warn("media_hash_cache_write_failed mediaId={}", mediaId, e);
        }
    }

    public MediaFile saveUploadedMedia(String filename, String fileUrl, Long userId, String md5, String sha256) {
        MediaFile mediaFile = new MediaFile();
        mediaFile.setFilename(normalizeVideoFilename(filename));
        mediaFile.setFilePath(fileUrl);
        mediaFile.setStatus("COMPLETED");
        mediaFile.setUploadTime(LocalDateTime.now(clock));
        mediaFile.setUserId(userId);
        mediaFile.setContentHash(md5);
        mediaFile.setSourceType("LOCAL");
        mediaFile.setSourceSha256(sha256);
        try {
            mediaFileMapper.insert(mediaFile);
            rememberContentHash(mediaFile.getId(), md5);
            invalidateUserList(userId);
            return mediaFile;
        } catch (RuntimeException e) {
            removeUploadedObject(fileUrl, e);
            throw e;
        }
    }

    public List<MediaFile> listByUser(Long userId) {
        String cacheKey = null;
        try {
            cacheKey = currentListCacheKey(userId);
            String cached = cacheKey == null ? null : redisTemplate.opsForValue().get(cacheKey);
            if (cached != null) {
                List<MediaFile> list = objectMapper.readValue(cached, new TypeReference<List<MediaFile>>() { });
                List<Long> ids = list.stream().map(MediaFile::getId).toList();
                if (ids.isEmpty()) return list;
                Set<Long> activeIds = mediaFileMapper.selectList(new QueryWrapper<MediaFile>()
                        .select("id").eq("user_id", userId).in("id", ids)).stream()
                        .map(MediaFile::getId).collect(java.util.stream.Collectors.toSet());
                return list.stream().filter(media -> activeIds.contains(media.getId())).toList();
            }
        } catch (Exception e) {
            log.warn("media_list_cache_read_failed userId={}", userId, e);
        }

        QueryWrapper<MediaFile> query = new QueryWrapper<>();
        List<MediaFile> mediaFiles = mediaFileMapper.selectList(
                query.select("id", "filename", "status", "cover_url", "upload_time")
                        .eq("user_id", userId)
                        .orderByDesc("id"));
        try {
            // Keep the generation captured before the DB query. A concurrent mutation
            // moves future readers to a new key even if this old query finishes later.
            if (cacheKey != null) redisTemplate.opsForValue().set(
                    cacheKey, objectMapper.writeValueAsString(mediaFiles), 30, TimeUnit.MINUTES);
        } catch (Exception e) {
            log.warn("media_list_cache_write_failed userId={}", userId, e);
        }
        return mediaFiles;
    }

    public String contentHash(Long mediaId) {
        if (!lifecycle.isActive(mediaId)) return null;
        try {
            String cached = redisTemplate.opsForValue().get(MEDIA_MD5_KEY_PREFIX + mediaId);
            if (cached != null && !cached.isBlank()) return cached;
        } catch (RuntimeException e) {
            log.warn("media_hash_cache_read_failed mediaId={}", mediaId, e);
        }

        MediaFile mediaFile = mediaFileMapper.selectById(mediaId);
        String persisted = mediaFile == null ? null : mediaFile.getContentHash();
        rememberContentHash(mediaId, persisted);
        return persisted;
    }

    public void deleteOwnedMedia(Long mediaId, Long userId) {
        List<MediaCleanupResource> resources = new java.util.ArrayList<>();
        lifecycle.markDeleted(mediaId, userId, resources, () -> {
            MediaFile row = mediaFileMapper.lockById(mediaId);
            if (row.getFilePath() != null && row.getFilePath().startsWith("http")) {
                resources.add(new MediaCleanupResource("OBJECT", row.getFilePath()));
            }
            String contextPayload = checkpointMapper.findPayload(mediaId, "media:context");
            if (contextPayload != null) {
                VideoContext context;
                try {
                    context = objectMapper.readValue(contextPayload, VideoContext.class);
                } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                    throw new IllegalStateException("无法保存历史清理引用", e);
                }
                context.segments().stream().flatMap(segment -> segment.evidenceFrames().stream())
                        .filter(frame -> !frame.contains("#timestampMs="))
                        .distinct().forEach(frame -> resources.add(new MediaCleanupResource(
                                !frame.contains("#") && minioUtils.isManagedFile(frame,
                                        "media/" + mediaId + "/evidence-frames")
                                        ? "OBJECT" : "RETAINED_UNKNOWN_OWNERSHIP", frame)));
            }
            resources.add(new MediaCleanupResource("RUNTIME_REDIS", mediaId.toString()));
            resources.add(new MediaCleanupResource("VECTOR", mediaId.toString()));
            checkpointMapper.deleteByMediaId(mediaId);
        });
        try {
            taskEvents.closeMedia(mediaId);
        } catch (RuntimeException e) {
            log.warn("media_stream_close_failed mediaId={} type={}", mediaId, e.getClass().getSimpleName());
        }
        if (reuseCandidates != null) reuseCandidates.invalidate(mediaId);
        invalidateUserList(userId);
    }

    public boolean exists(Long mediaId) {
        return lifecycle.isActive(mediaId);
    }

    public void purgeRuntimeArtifacts(Long mediaId) {
        cleanup.cleanupNow(mediaId);
    }

    public void invalidateUserList(Long userId) {
        if (userId == null) return;
        try {
            String generationKey = userListKey(userId) + ":generation";
            String previous = redisTemplate.opsForValue().get(generationKey);
            redisTemplate.opsForValue().set(generationKey, UUID.randomUUID().toString());
            if (previous != null) redisTemplate.delete(userListKey(userId) + ":" + previous);
        } catch (RuntimeException e) {
            log.warn("media_list_cache_invalidation_failed userId={}", userId, e);
        }
    }

    public String readableSource(String source) {
        return minioUtils.readableSource(source);
    }

    public String publicReadableSource(String source) {
        return minioUtils.publicReadableSource(source);
    }

    public String normalizeVideoFilename(String filename) {
        if (filename == null || filename.isBlank()) {
            throw new IllegalArgumentException("视频文件名不能为空");
        }
        String normalized = filename.replace('\\', '/');
        normalized = normalized.substring(normalized.lastIndexOf('/') + 1).trim();
        if (normalized.isBlank() || normalized.length() > 255) {
            throw new IllegalArgumentException("视频文件名无效或过长");
        }
        String suffix = fileSuffix(normalized).toLowerCase(java.util.Locale.ROOT);
        if (!VIDEO_SUFFIXES.contains(suffix)) {
            throw new IllegalArgumentException("仅支持 MP4、MOV、MKV、AVI、WEBM 和 M4V 视频");
        }
        return normalized;
    }

    public MediaFile requireOwnedMedia(Long mediaId, Long userId) {
        return lifecycle.requireOwned(mediaId, userId);
    }

    private String calculateMd5(InputStream inputStream) throws IOException {
        MessageDigest digest = md5Digest();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = inputStream.read(buffer)) != -1) {
            digest.update(buffer, 0, read);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private MessageDigest md5Digest() {
        try {
            return MessageDigest.getInstance("MD5");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 is not available", e);
        }
    }

    private String userListKey(Long userId) {
        return "media:list:v3:user:" + userId;
    }

    private String currentListCacheKey(Long userId) {
        String generationKey = userListKey(userId) + ":generation";
        String generation = redisTemplate.opsForValue().get(generationKey);
        if (generation == null) {
            String fresh = UUID.randomUUID().toString();
            generation = Boolean.TRUE.equals(redisTemplate.opsForValue().setIfAbsent(generationKey, fresh))
                    ? fresh : redisTemplate.opsForValue().get(generationKey);
        }
        return generation == null ? null : userListKey(userId) + ":" + generation;
    }

    private String fileSuffix(String filename) {
        int dot = filename.lastIndexOf('.');
        return dot >= 0 ? filename.substring(dot) : "";
    }

    private void removeUploadedObject(String fileUrl, RuntimeException originalError) {
        try {
            minioUtils.removeFile(fileUrl);
        } catch (RuntimeException cleanupError) {
            originalError.addSuppressed(cleanupError);
            log.warn("uploaded_object_rollback_failed path={}", fileUrl, cleanupError);
        }
    }
}
