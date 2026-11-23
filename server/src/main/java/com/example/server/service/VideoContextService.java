package com.example.server.service;

import com.example.server.dto.FixedMediaMaterials;
import com.example.server.dto.FixedMediaMaterials.*;
import com.example.server.dto.MediaCleanupResource;
import com.example.server.dto.VideoContext;
import com.example.server.entity.MediaFile;
import com.example.server.service.source.SourceIdentity;
import com.example.server.utils.MinioUtils;
import com.example.server.utils.OcrUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;
import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

@Service
public class VideoContextService {
    private static final Logger log = LoggerFactory.getLogger(VideoContextService.class);
    private static final Pattern PTS_TIME = Pattern.compile("pts_time:([-+0-9.eE]+)");
    private final SegmentedTranscriptionService transcriptionService;
    private final OcrUtils ocrUtils;
    private final MinioUtils minioUtils;
    private final ThreadPoolTaskExecutor asrExecutor;
    private final ThreadPoolTaskExecutor ocrExecutor;
    private final AgentTelemetry telemetry;
    private final MediaLifecycleService lifecycle;
    private final SubtitleSelectionService subtitles;
    private final ObjectMapper json;

    @Autowired
    public VideoContextService(SegmentedTranscriptionService transcriptionService, OcrUtils ocrUtils,
                               MinioUtils minioUtils,
                               @Qualifier("asrExecutor") ThreadPoolTaskExecutor asrExecutor,
                               @Qualifier("ocrExecutor") ThreadPoolTaskExecutor ocrExecutor,
                               AgentTelemetry telemetry, MediaLifecycleService lifecycle,
                               SubtitleSelectionService subtitles, ObjectMapper json) {
        this.transcriptionService = transcriptionService;
        this.ocrUtils = ocrUtils;
        this.minioUtils = minioUtils;
        this.asrExecutor = asrExecutor;
        this.ocrExecutor = ocrExecutor;
        this.telemetry = telemetry;
        this.lifecycle = lifecycle;
        this.subtitles = subtitles;
        this.json = json;
    }

    public VideoContextService(SegmentedTranscriptionService transcriptionService, OcrUtils ocrUtils,
                               MinioUtils minioUtils, ThreadPoolTaskExecutor asrExecutor,
                               ThreadPoolTaskExecutor ocrExecutor, AgentTelemetry telemetry,
                               MediaLifecycleService lifecycle) {
        this(transcriptionService, ocrUtils, minioUtils, asrExecutor, ocrExecutor, telemetry, lifecycle, null, new ObjectMapper());
    }

    public VideoContext build(String videoPath, String userGoal) { return build(videoPath, userGoal, null); }
    public VideoContext build(String videoPath, String userGoal, String traceId) {
        throw new IllegalArgumentException("VideoContext 构建必须指定媒体");
    }

    public VideoContext build(Long mediaId, String videoPath, String userGoal, String traceId) {
        FixedMediaMaterials material = prepare(mediaId, videoPath, traceId, "compat-" + UUID.randomUUID());
        return new VideoContext(material.context().source(), userGoal, material.context().segments());
    }

    public FixedMediaMaterials prepare(Long mediaId, String videoPath, String traceId, String attemptId) {
        return prepare(mediaId, videoPath, traceId, attemptId, () -> { });
    }

    public FixedMediaMaterials prepare(Long mediaId, String videoPath, String traceId, String attemptId, Runnable guard) {
        if (attemptId == null || attemptId.isBlank()) throw new IllegalArgumentException("材料准备必须指定 attemptId");
        checkWork(guard);
        var media = lifecycle.requireActive(mediaId);
        SourceIdentity identity = null;
        if (media != null && media.getSourceIdentity() != null && !media.getSourceIdentity().isBlank()) {
            try { identity = json.readValue(media.getSourceIdentity(), SourceIdentity.class); }
            catch (Exception failure) { throw new IllegalStateException("媒体来源身份无法读取", failure); }
        }
        final SourceIdentity sourceIdentity = identity;
        final InputIdentity inputIdentity = inputIdentity(media, sourceIdentity);
        String readable = minioUtils.readableSource(videoPath);
        Path workDir = Path.of(System.getProperty("java.io.tmpdir"), "video-context-" + UUID.randomUUID());
        CountDownLatch finished = new CountDownLatch(2);
        Future<TextMaterial> textFuture = null;
        Future<List<FrameMaterial>> frameFuture = null;
        boolean cleanup = true;
        try {
            Files.createDirectories(workDir);
            textFuture = submit(asrExecutor, finished, () -> {
                try { return prepareText(sourceIdentity, readable, workDir, traceId, guard); }
                finally { finished.countDown(); }
            }, new TextMaterial("NONE", null, null, "UNKNOWN", null, null, List.of(), List.of()));
            frameFuture = submit(ocrExecutor, finished, () -> {
                try { return extractKeyFrames(mediaId, attemptId, readable, workDir.resolve("frames"), traceId, guard); }
                catch (FixedMaterialStore.MaterialCoordinationException lost) { throw lost; }
                catch (EvidenceLifecycleException failure) { throw failure; }
                catch (Exception failure) {
                    telemetry.increment(traceId, "ocrBranchFailures", 1);
                    log.warn("video_context_frame_branch_failed", failure);
                    return List.of();
                } finally { finished.countDown(); }
            }, List.of());
            long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(60);
            TextMaterial text = await(textFuture, deadline);
            List<FrameMaterial> frames = await(frameFuture, deadline);
            checkWork(guard);
            lifecycle.requireActive(mediaId);
            VideoContext context = FixedMaterialContext.compose(videoPath, text, frames);
            if (context.segments().isEmpty()) throw new IllegalStateException("视频未解析出有效文字或真实画面");
            var material = new FixedMediaMaterials("s4-v2", null, "text-v1", "context-v1", text, frames,
                    context, inputIdentity);
            return new FixedMediaMaterials(material.schemaVersion(), FixedMaterialFingerprint.calculate(material),
                    material.normalizationVersion(), material.contextVersion(), text, frames, context,
                    inputIdentity);
        } catch (Exception failure) {
            if (textFuture != null && !textFuture.isDone()) textFuture.cancel(true);
            if (frameFuture != null && !frameFuture.isDone()) frameFuture.cancel(true);
            // 上传义务属于 attempt 清单，失败后不能直接删除可能已经被发布的对象。
            try { cleanup = finished.await(10, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); cleanup = false; }
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            if (failure instanceof FixedMaterialStore.MaterialCoordinationException lost) throw lost;
            throw new IllegalStateException("VideoContext 构建失败", failure);
        } finally {
            if (cleanup) deleteDirectory(workDir);
            else log.warn("video_context_workdir_retained path={} reason=branch_still_running", workDir);
        }
    }

    private InputIdentity inputIdentity(MediaFile media, SourceIdentity identity) {
        String platform = identity == null ? media.getSourceType()
                : identity.platform() == null ? identity.sourceType() : identity.platform();
        return new InputIdentity(media.getSourceSha256(), platform,
                identity == null ? null : identity.videoId(),
                identity == null ? null : identity.part(),
                identity == null ? null : identity.memberId());
    }

    private TextMaterial prepareText(SourceIdentity identity, String videoPath, Path workDir, String traceId, Runnable guard) {
        checkWork(guard);
        TextMaterial selected = subtitles == null ? null : subtitles.select(identity, workDir.resolve("subtitles"), () -> checkWork(guard));
        if (selected != null && "SUBTITLE".equals(selected.kind())) return selected;
        List<TrackAttempt> attempts = selected == null ? List.of() : selected.attempts();
        try {
            checkWork(guard);
            var observations = transcriptionService.transcribe(videoPath, workDir.resolve("audio"), traceId, () -> checkWork(guard)).stream()
                    .map(s -> new TextObservation(s.startMs(), s.endMs(), s.text(), SubtitleSelectionService.normalize(s.text()),
                            s.precision(), s.status())).toList();
            boolean usable = observations.stream().anyMatch(observation ->
                    "VALID".equals(observation.status()) && observation.normalizedText() != null
                            && !observation.normalizedText().isBlank());
            return new TextMaterial(usable ? "ASR" : "NONE", null, null, "FRAGMENT", null, null,
                    observations, attempts);
        } catch (FixedMaterialStore.MaterialCoordinationException lost) { throw lost; }
        catch (Exception failure) {
            telemetry.increment(traceId, "asrBranchFailures", 1);
            log.warn("video_context_asr_branch_failed", failure);
            return new TextMaterial("NONE", null, null, "UNKNOWN", null, null, List.of(), attempts);
        }
    }

    private <T> T await(Future<T> future, long deadline) throws Exception {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new TimeoutException("VideoContext 总时间预算已耗尽");
        try { return future.get(remaining, TimeUnit.NANOSECONDS); }
        catch (ExecutionException failed) {
            if (failed.getCause() instanceof RuntimeException cause) throw cause;
            throw failed;
        }
    }

    private <T> Future<T> submit(ThreadPoolTaskExecutor executor, CountDownLatch finished, Callable<T> work, T unavailable) {
        try { return executor.submit(work); }
        catch (RejectedExecutionException failure) {
            finished.countDown();
            log.warn("video_context_branch_rejected", failure);
            return CompletableFuture.completedFuture(unavailable);
        }
    }

    private List<FrameMaterial> extractKeyFrames(Long mediaId, String attemptId, String videoPath,
                                                Path frameDir, String traceId, Runnable guard) throws Exception {
        checkWork(guard);
        Files.createDirectories(frameDir);
        List<Long> timestamps = new ArrayList<>();
        runCommand(List.of("ffmpeg", "-y", "-i", videoPath,
                "-vf", "select=eq(n\\,0)+gt(scene\\,0.35)+gte(t-prev_selected_t\\,30),showinfo",
                "-fps_mode", "vfr", frameDir.resolve("frame_%06d.jpg").toString()), timestamps);
        List<Path> files;
        try (var paths = Files.list(frameDir)) { files = paths.filter(Files::isRegularFile).sorted().toList(); }
        // 无法一一对应真实 PTS 时不能借用相邻帧或固定间隔补造时间。
        if (files.size() != timestamps.size()) throw new IllegalStateException("关键帧与实际 PTS 不匹配");
        List<FrameMaterial> result = new ArrayList<>();
        Long previousHash = null;
        for (int i = 0; i < files.size(); i++) {
            checkWork(guard);
            Path file = files.get(i);
            long imageHash = differenceHash(file.toFile());
            if (previousHash != null && Long.bitCount(previousHash ^ imageHash) <= 5) continue;
            previousHash = imageHash;
            long timestamp = timestamps.get(i);
            if (timestamp < 0) continue;
            String ocrText = "";
            String ocrStatus;
            checkWork(guard);
            try {
                telemetry.increment(traceId, "ocrCalls", 1);
                ocrText = ocrUtils.recognize(file.toFile());
                if (ocrText == null) ocrText = "";
                ocrStatus = ocrText.isBlank() ? "EMPTY" : "VALID";
            } catch (RuntimeException failure) {
                telemetry.increment(traceId, "ocrFrameFailures", 1);
                ocrStatus = "FAILED";
            }
            String sha256 = FixedMaterialFingerprint.sha256(Files.readAllBytes(file));
            checkWork(guard);
            String frameUrl = uploadEvidenceFrame(mediaId, attemptId, file.toFile(), traceId);
            result.add(new FrameMaterial(timestamp, sha256, ocrText, ocrStatus, frameUrl,
                    frameUrl == null ? "WRITE_UNKNOWN" : "AVAILABLE"));
        }
        return List.copyOf(result);
    }

    private String uploadEvidenceFrame(Long mediaId, String attemptId, File file, String traceId) {
        String name = "media/" + mediaId + "/evidence-frames/" + UUID.randomUUID() + ".jpg";
        String url = minioUtils.objectUrl(name);
        String token;
        try { token = lifecycle.reserveCandidate(mediaId, attemptId, new MediaCleanupResource("OBJECT", url), Duration.ofSeconds(120)); }
        catch (RuntimeException failure) { throw new EvidenceLifecycleException(failure); }
        try { minioUtils.uploadLocalObject(file, name); }
        catch (Exception failure) {
            telemetry.increment(traceId, "frameUploadFailures", 1);
            try { lifecycle.settleCandidate(mediaId, token, false); }
            catch (RuntimeException settlement) { throw new EvidenceLifecycleException(settlement); }
            return null;
        }
        try { lifecycle.settleCandidate(mediaId, token, true); }
        catch (RuntimeException failure) { throw new EvidenceLifecycleException(failure); }
        return url;
    }

    private static void checkWork(Runnable guard) {
        if (Thread.currentThread().isInterrupted()) {
            throw new FixedMaterialStore.MaterialCoordinationException("MATERIAL_WORK_INTERRUPTED");
        }
        guard.run();
    }

    public void deleteEvidenceFrames(VideoContext context) {
        if (context == null) return;
        RuntimeException failure = null;
        for (String frame : context.segments().stream().flatMap(s -> s.evidenceFrames().stream())
                .filter(minioUtils::isEvidenceFrame).distinct().toList()) {
            try { minioUtils.removeFile(frame); }
            catch (RuntimeException error) {
                if (failure == null) failure = new IllegalStateException("关键帧清理失败", error);
                else failure.addSuppressed(error);
            }
        }
        if (failure != null) throw failure;
    }

    private long differenceHash(File file) throws Exception {
        BufferedImage source = ImageIO.read(file);
        if (source == null) throw new IllegalArgumentException("无效关键帧图像");
        BufferedImage scaled = new BufferedImage(9, 8, BufferedImage.TYPE_BYTE_GRAY);
        Graphics2D graphics = scaled.createGraphics();
        try { graphics.drawImage(source, 0, 0, 9, 8, null); } finally { graphics.dispose(); }
        long hash = 0;
        for (int y = 0; y < 8; y++) for (int x = 0; x < 8; x++) {
            hash <<= 1;
            if (scaled.getRGB(x, y) > scaled.getRGB(x + 1, y)) hash |= 1;
        }
        return hash;
    }

    void runCommand(List<String> command, List<Long> timestamps) throws Exception {
        Path logPath = Files.createTempFile("frameread-ffmpeg-", ".log");
        Process process = null;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(logPath.toFile()).start();
            if (!process.waitFor(15, TimeUnit.MINUTES)) throw new IllegalStateException("FFmpeg 执行超时");
            if (process.exitValue() != 0) throw new IllegalStateException("FFmpeg 执行失败");
            try (var lines = Files.lines(logPath)) {
                lines.filter(line -> line.contains("showinfo")).forEach(line -> {
                    var match = PTS_TIME.matcher(line);
                    if (match.find()) {
                        double time = Double.parseDouble(match.group(1));
                        if (!Double.isFinite(time)) throw new IllegalStateException("无效关键帧 PTS");
                        timestamps.add(Math.round(time * 1000));
                    }
                });
            }
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            Files.deleteIfExists(logPath);
        }
    }

    private void deleteDirectory(Path directory) {
        if (!Files.exists(directory)) return;
        try (var paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); }
                catch (Exception failure) { log.warn("temporary_file_cleanup_failed path={}", path, failure); }
            });
        } catch (Exception failure) { log.warn("temporary_directory_cleanup_failed path={}", directory, failure); }
    }

    private static class EvidenceLifecycleException extends IllegalStateException {
        EvidenceLifecycleException(RuntimeException cause) { super("关键帧资源生命周期操作失败", cause); }
    }
}
