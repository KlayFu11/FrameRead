package com.example.server.service;

import com.example.server.dto.TranscriptSegment;
import com.example.server.utils.AliyunAsrUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.sound.sampled.AudioSystem;

@Service
public class SegmentedTranscriptionService {

    private static final Logger log = LoggerFactory.getLogger(SegmentedTranscriptionService.class);

    private final AliyunAsrUtils aliyunAsrUtils;
    private final AgentTelemetry telemetry;

    public SegmentedTranscriptionService(AliyunAsrUtils aliyunAsrUtils, AgentTelemetry telemetry) {
        this.aliyunAsrUtils = aliyunAsrUtils;
        this.telemetry = telemetry;
    }

    public List<TranscriptSegment> transcribe(String videoPath, Path audioDir, String traceId) throws Exception {
        return transcribe(videoPath, audioDir, traceId, () -> { });
    }

    public List<TranscriptSegment> transcribe(String videoPath, Path audioDir, String traceId, Runnable guard) throws Exception {
        guard.run();
        Files.createDirectories(audioDir);
        Path outputPattern = audioDir.resolve("audio_%03d.wav");
        runFfmpeg(videoPath, outputPattern);

        List<Path> audioFiles;
        try (var paths = Files.list(audioDir)) {
            audioFiles = paths.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().matches("audio_[0-9]+\\.wav"))
                    .sorted(Comparator.comparingInt(path -> Integer.parseInt(path.getFileName().toString().substring(6,
                            path.getFileName().toString().length() - 4)))).toList();
        }

        List<TranscriptSegment> result = new ArrayList<>();
        long startMs = 0;
        for (int i = 0; i < audioFiles.size(); i++) {
            guard.run();
            Path audioFile = audioFiles.get(i);
            long durationMs;
            try (var audio = AudioSystem.getAudioInputStream(audioFile.toFile())) {
                if (audio.getFrameLength() <= 0 || audio.getFormat().getFrameRate() <= 0)
                    throw new IllegalStateException("无法测量 ASR 分片时长");
                durationMs = Math.round(audio.getFrameLength() * 1000.0 / audio.getFormat().getFrameRate());
            }
            long endMs = Math.addExact(startMs, durationMs);
            if (durationMs <= 0) throw new IllegalStateException("ASR 分片时长无效");
            try {
                telemetry.increment(traceId, "asrCalls", 1);
                String text = aliyunAsrUtils.audioToText(audioFile.toString());
                result.add(new TranscriptSegment(startMs, endMs, text));
            } catch (RuntimeException e) {
                result.add(new TranscriptSegment(startMs, endMs, "", "FRAGMENT", "FAILED"));
                telemetry.increment(traceId, "asrSegmentFailures", 1);
                log.warn("asr_segment_failed segment={} file={}", i, audioFile.getFileName(), e);
            }
            guard.run();
            startMs = endMs;
        }
        return result;
    }

    public String transcribeToText(String videoPath) {
        Path workDir = Path.of(System.getProperty("java.io.tmpdir"), "transcription-" + UUID.randomUUID());
        try {
            List<TranscriptSegment> segments = transcribe(videoPath, workDir, null);
            if (segments.stream().noneMatch(s -> "VALID".equals(s.status()))
                    && segments.stream().anyMatch(s -> "FAILED".equals(s.status())))
                throw new IllegalStateException("所有 ASR 分片均无可用结果");
            return segments.stream()
                    .map(TranscriptSegment::text)
                    .filter(text -> !text.isBlank())
                    .collect(java.util.stream.Collectors.joining("\n"));
        } catch (Exception e) {
            throw new IllegalStateException("视频转写失败", e);
        } finally {
            deleteDirectory(workDir);
        }
    }

    void runFfmpeg(String videoPath, Path outputPattern) throws Exception {
        Process process = new ProcessBuilder(
                "ffmpeg", "-y", "-i", videoPath,
                "-vn", "-acodec", "pcm_s16le", "-ac", "1", "-ar", "16000",
                "-f", "segment", "-segment_time", "60", "-reset_timestamps", "1",
                outputPattern.toString())
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start();
        try {
            if (!process.waitFor(15, TimeUnit.MINUTES)) {
                process.destroyForcibly();
                throw new IllegalStateException("FFmpeg 执行超时");
            }
            if (process.exitValue() != 0) throw new IllegalStateException("FFmpeg 执行失败");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private void deleteDirectory(Path directory) {
        if (!Files.exists(directory)) return;
        try (var paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (Exception e) {
                    log.warn("transcription_temporary_file_cleanup_failed path={}", path, e);
                }
            });
        } catch (Exception e) {
            log.warn("transcription_temporary_directory_cleanup_failed path={}", directory, e);
        }
    }
}
