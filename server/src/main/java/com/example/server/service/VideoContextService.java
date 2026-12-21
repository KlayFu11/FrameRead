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
import org.springframework.beans.factory.annotation.Value;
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
    /** 跨媒体复用必须与产生材料的规则版本一致；改变文本清洗或上下文合并规则时递增。 */
    public static final String NORMALIZATION_VERSION = "text-v1";
    public static final String CONTEXT_VERSION = "context-v1";
    private static final String SCHEMA_VERSION = "s4-v2";
    private final SegmentedTranscriptionService transcriptionService;
    private final OcrUtils ocrUtils;
    private final MinioUtils minioUtils;
    private final ThreadPoolTaskExecutor asrExecutor;
    private final ThreadPoolTaskExecutor ocrExecutor;
    private final AgentTelemetry telemetry;
    private final MediaLifecycleService lifecycle;
    private final SubtitleSelectionService subtitles;
    private final ObjectMapper json;
    private final FixedMaterialReuseService reuse;
    private final FixedMaterialStore materials;
    @Value("${materials.reuse.source-wait-ms:5000}") private long reuseSourceWaitMs = 5_000;
    @Value("${tool.ffmpeg.dir:}") private String ffmpegDir = "";

    @Autowired
    public VideoContextService(SegmentedTranscriptionService transcriptionService, OcrUtils ocrUtils,
                               MinioUtils minioUtils,
                               @Qualifier("asrExecutor") ThreadPoolTaskExecutor asrExecutor,
                               @Qualifier("ocrExecutor") ThreadPoolTaskExecutor ocrExecutor,
                               AgentTelemetry telemetry, MediaLifecycleService lifecycle,
                               SubtitleSelectionService subtitles, ObjectMapper json,
                               FixedMaterialReuseService reuse, FixedMaterialStore materials) {
        this.transcriptionService = transcriptionService;
        this.ocrUtils = ocrUtils;
        this.minioUtils = minioUtils;
        this.asrExecutor = asrExecutor;
        this.ocrExecutor = ocrExecutor;
        this.telemetry = telemetry;
        this.lifecycle = lifecycle;
        this.subtitles = subtitles;
        this.json = json;
        this.reuse = reuse;
        this.materials = materials;
    }

    /** 保留既有测试装配：没有复用提示和对象存储写入时只执行本地材料准备。 */
    public VideoContextService(SegmentedTranscriptionService transcriptionService, OcrUtils ocrUtils,
                               MinioUtils minioUtils,
                               @Qualifier("asrExecutor") ThreadPoolTaskExecutor asrExecutor,
                               @Qualifier("ocrExecutor") ThreadPoolTaskExecutor ocrExecutor,
                               AgentTelemetry telemetry, MediaLifecycleService lifecycle,
                               SubtitleSelectionService subtitles, ObjectMapper json) {
        this(transcriptionService, ocrUtils, minioUtils, asrExecutor, ocrExecutor, telemetry, lifecycle,
                subtitles, json, null, null);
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
        return prepare(mediaId, videoPath, traceId, attemptId, () -> { }, null);
    }

    public FixedMediaMaterials prepare(Long mediaId, String videoPath, String traceId, String attemptId, Runnable guard) {
        return prepare(mediaId, videoPath, traceId, attemptId, guard, null);
    }

    public FixedMediaMaterials prepare(Long mediaId, String videoPath, String traceId, String attemptId,
                                       Runnable guard, FixedMaterialStore.BuildClaim claim) {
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
        // 候选核验和本次选源共用等待窗口。读取候选只涉及源媒体，超过窗口即可开始本地准备。
        final FutureTask<FixedMaterialReuseService.ReusePlan> reusePlan = reuse == null ? null
                : new FutureTask<>(() -> reuse.plan(media));
        final long reuseDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1, reuseSourceWaitMs));
        String readable = minioUtils.readableSource(videoPath);
        Path workDir = Path.of(System.getProperty("java.io.tmpdir"), "video-context-" + UUID.randomUUID());
        CountDownLatch finished = new CountDownLatch(2);
        CompletableFuture<TextMaterial> selectionReady = new CompletableFuture<>();
        Future<TextMaterial> textFuture = null;
        Future<List<FrameMaterial>> frameFuture = null;
        boolean cleanup = true;
        try {
            Files.createDirectories(workDir);
            if (reusePlan != null) Thread.startVirtualThread(reusePlan);
            textFuture = submit(asrExecutor, finished, () -> {
                try {
                    TextMaterial selected = selectSubtitles(sourceIdentity, workDir, guard, selectionReady);
                    return prepareText(readable, workDir, traceId, guard, reusePlan, reuseDeadline, selected);
                } finally {
                    if (!selectionReady.isDone()) selectionReady.complete(emptyText());
                    finished.countDown();
                }
            }, emptyText(), () -> selectionReady.complete(emptyText()));
            frameFuture = submit(ocrExecutor, finished, () -> {
                try {
                    return prepareFrames(mediaId, attemptId, readable, workDir.resolve("frames"), traceId, guard,
                            reusePlan, reuseDeadline, selectionReady, claim);
                } catch (FixedMaterialStore.MaterialCoordinationException lost) { throw lost; }
                catch (EvidenceLifecycleException failure) { throw failure; }
                catch (Exception failure) {
                    telemetry.increment(traceId, "ocrBranchFailures", 1);
                    log.warn("video_context_frame_branch_failed", failure);
                    return List.of();
                } finally { finished.countDown(); }
            }, List.of(), null);
            long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(60);
            TextMaterial text = await(textFuture, deadline);
            List<FrameMaterial> frames = await(frameFuture, deadline);
            checkWork(guard);
            lifecycle.requireActive(mediaId);
            VideoContext context = FixedMaterialContext.compose(videoPath, text, frames);
            if (context.segments().isEmpty()) throw new IllegalStateException("视频未解析出有效文字或真实画面");
            var material = new FixedMediaMaterials(SCHEMA_VERSION, null, NORMALIZATION_VERSION, CONTEXT_VERSION,
                    text, frames, context, inputIdentity);
            return new FixedMediaMaterials(material.schemaVersion(), FixedMaterialFingerprint.calculate(material),
                    material.normalizationVersion(), material.contextVersion(), text, frames, context,
                    inputIdentity);
        } catch (Exception failure) {
            if (!selectionReady.isDone()) selectionReady.cancel(true);
            if (textFuture != null && !textFuture.isDone()) textFuture.cancel(true);
            if (frameFuture != null && !frameFuture.isDone()) frameFuture.cancel(true);
            // 上传义务属于 attempt 清单，失败后不能直接删除可能已经被发布的对象。
            try { cleanup = finished.await(10, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); cleanup = false; }
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            if (failure instanceof FixedMaterialStore.MaterialCoordinationException lost) throw lost;
            throw new IllegalStateException("VideoContext 构建失败", failure);
        } finally {
            if (reusePlan != null) reusePlan.cancel(true);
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

    private TextMaterial selectSubtitles(SourceIdentity sourceIdentity, Path workDir, Runnable guard,
                                         CompletableFuture<TextMaterial> selectionReady) {
        try {
            checkWork(guard);
            TextMaterial selected = subtitles == null ? null
                    : subtitles.select(sourceIdentity, workDir.resolve("subtitles"), () -> checkWork(guard));
            TextMaterial resolved = selected == null ? emptyText() : selected;
            selectionReady.complete(resolved);
            return resolved;
        } catch (FixedMaterialStore.MaterialCoordinationException lost) {
            selectionReady.completeExceptionally(lost);
            throw lost;
        } catch (Error error) {
            selectionReady.completeExceptionally(error);
            throw error;
        } catch (Exception failure) {
            log.warn("video_context_subtitle_branch_failed", failure);
            TextMaterial fallback = emptyText();
            selectionReady.complete(fallback);
            return fallback;
        } finally {
            if (!selectionReady.isDone()) {
                selectionReady.complete(emptyText());
            }
        }
    }

    private TextMaterial prepareText(String videoPath, Path workDir, String traceId, Runnable guard,
                                     Future<FixedMaterialReuseService.ReusePlan> planFuture, long reuseDeadline,
                                     TextMaterial selected) {
        checkWork(guard);
        if (selected != null && "SUBTITLE".equals(selected.kind())) return selected;
        var plan = withinReuseBudget(planFuture, reuseDeadline);
        if (reuse != null && plan != null) {
            TextMaterial reused = reuse.textCandidate(plan, selected);
            if (reused != null) {
                // 本次字幕不可用时采用已核验的同源转写，转写调用为零。
                telemetry.increment(traceId, "textReuseHits", 1);
                return adoptedText(reused, selected);
            }
        }
        List<TrackAttempt> attempts = selected == null ? List.of() : selected.attempts();
        try {
            checkWork(guard);
            var segments = transcriptionService.transcribe(videoPath, workDir.resolve("audio"), traceId, () -> checkWork(guard));
            var observations = segments.stream()
                    .map(s -> new TextObservation(s.startMs(), s.endMs(), s.text(), SubtitleSelectionService.normalize(s.text()),
                            s.precision(), s.status())).toList();
            boolean usable = observations.stream().anyMatch(observation ->
                    "VALID".equals(observation.status()) && observation.normalizedText() != null
                            && !observation.normalizedText().isBlank());
            return new TextMaterial(usable ? "ASR" : "NONE", null, null, "FRAGMENT", null, null,
                    observations, attempts, usable ? transcriptionService.asrProcessing(segments) : null);
        } catch (FixedMaterialStore.MaterialCoordinationException lost) { throw lost; }
        catch (Exception failure) {
            telemetry.increment(traceId, "asrBranchFailures", 1);
            log.warn("video_context_asr_branch_failed", failure);
            return new TextMaterial("NONE", null, null, "UNKNOWN", null, null, List.of(), attempts);
        }
    }

    /** 整份材料只在有提示时等待本次选源；失配、到界或源消失都回到本地画面处理。 */
    private List<FrameMaterial> prepareFrames(Long mediaId, String attemptId, String videoPath, Path frameDir,
                                              String traceId, Runnable guard,
                                              Future<FixedMaterialReuseService.ReusePlan> planFuture, long reuseDeadline,
                                              Future<TextMaterial> selectionFuture,
                                              FixedMaterialStore.BuildClaim claim) throws Exception {
        var plan = materials == null || claim == null ? null : withinReuseBudget(planFuture, reuseDeadline);
        if (plan != null && plan.hasWholeHint()) {
            TextMaterial selected = withinReuseBudget(selectionFuture, reuseDeadline);
            if (selected != null) {
                FixedMediaMaterials whole = reuse.wholeCandidate(plan, selected);
                if (whole != null) {
                    try {
                        List<FrameMaterial> copied = materials.copyFrames(claim, whole);
                        telemetry.increment(traceId, "wholeMaterialReuseHits", 1);
                        return copied;
                    } catch (FixedMaterialStore.ReuseSourceUnavailableException sourceGone) {
                        telemetry.increment(traceId, "materialReuseSourceGone", 1);
                        log.warn("video_context_reuse_source_gone mediaId={}", mediaId, sourceGone);
                    } catch (FixedMaterialStore.ReuseMaterialMismatchException mismatch) {
                        telemetry.increment(traceId, "materialReuseMismatch", 1);
                        log.warn("video_context_reuse_material_mismatch mediaId={}", mediaId, mismatch);
                    }
                } else {
                    telemetry.increment(traceId, "materialReuseMismatch", 1);
                    log.debug("REUSE_MATERIAL_MISMATCH mediaId={}", mediaId);
                }
            }
        }
        return extractKeyFrames(mediaId, attemptId, videoPath, frameDir, traceId, guard);
    }

    private <T> T withinReuseBudget(Future<T> future, long deadline) {
        if (future == null) return null;
        try {
            return future.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException overdue) {
            telemetry.incrementCurrent("materialReuseWaitTimeouts", 1);
            return null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new FixedMaterialStore.MaterialCoordinationException("MATERIAL_WORK_INTERRUPTED");
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof FixedMaterialStore.MaterialCoordinationException lost) throw lost;
            log.warn("video_context_reuse_probe_failed", failed.getCause());
            return null;
        }
    }

    private static TextMaterial adoptedText(TextMaterial source, TextMaterial localSelection) {
        List<TrackAttempt> attempts = new ArrayList<>();
        if (localSelection != null && localSelection.attempts() != null) {
            attempts.addAll(localSelection.attempts());
        }
        if (source != null && source.attempts() != null) {
            // 目标本次的失败诊断保留，但采用轨道必须来自实际复用的源材料。
            source.attempts().stream()
                    .filter(attempt -> attempt != null && "ADOPTED".equals(attempt.outcome()))
                    .forEach(attempts::add);
        }
        return new TextMaterial(source.kind(), source.language(), source.subtitleType(), source.precision(),
                source.originalFormat(), source.original(), source.observations(), List.copyOf(attempts), source.processing());
    }

    private static TextMaterial emptyText() {
        return new TextMaterial("NONE", null, null, "UNKNOWN", null, null, List.of(), List.of());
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

    private <T> Future<T> submit(ThreadPoolTaskExecutor executor, CountDownLatch finished, Callable<T> work,
                                 T unavailable, Runnable onRejected) {
        try { return executor.submit(work); }
        catch (RejectedExecutionException failure) {
            if (onRejected != null) onRejected.run();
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
        runCommand(List.of(com.example.server.utils.FfmpegExecutable.resolve(ffmpegDir), "-y", "-i", videoPath,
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
