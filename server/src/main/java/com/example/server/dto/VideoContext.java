package com.example.server.dto;

import java.util.List;

/**
 * 将视频中的语音和画面信息按时间轴整理成 Agent 可消费的统一上下文。
 */
public record VideoContext(
        String source,
        String userGoal,
        List<VideoSegment> segments,
        MaterialBinding binding
) {
    /** 兼容已有 checkpoint/context 载荷，旧材料没有固定绑定。 */
    public VideoContext(String source, String userGoal, List<VideoSegment> segments) {
        this(source, userGoal, segments, null);
    }

    public VideoContext {
        if (source == null || source.isBlank()) throw new IllegalArgumentException("video source is required");
        userGoal = userGoal == null ? "" : userGoal.trim();
        segments = segments == null ? List.of() : List.copyOf(segments);
    }

    /** 构造新的执行目标，同时保留固定材料绑定。 */
    public VideoContext withGoal(String goal) {
        return new VideoContext(source, goal, segments, binding);
    }

    /** 构造检索/重试子视图，同时保留固定材料绑定。 */
    public VideoContext withSegments(List<VideoSegment> selectedSegments) {
        return new VideoContext(source, userGoal, selectedSegments, binding);
    }

    /** 将已发布的固定材料事实绑定到上下文执行视图。 */
    public VideoContext bind(MaterialBinding materialBinding) {
        return new VideoContext(source, userGoal, segments, materialBinding);
    }

    public record MaterialBinding(String fingerprint, String checkpointKey,
                                  String textSourceKind, String timePrecision) {
        public MaterialBinding {
            if (fingerprint == null || !fingerprint.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("material fingerprint must be a lowercase SHA-256");
            }
            checkpointKey = checkpointKey == null || checkpointKey.isBlank()
                    ? "media:fixed-materials" : checkpointKey;
            // C-V 旧材料以 SUBTITLE 保存；消费面统一使用 SPEC 的 PLATFORM_SUBTITLE。
            if (textSourceKind != null && "SUBTITLE".equalsIgnoreCase(textSourceKind)) {
                textSourceKind = "PLATFORM_SUBTITLE";
            }
            textSourceKind = textSourceKind == null ? "UNKNOWN" : textSourceKind;
            timePrecision = timePrecision == null ? "UNKNOWN" : timePrecision;
        }
    }

    public record VideoSegment(
            long startMs,
            long endMs,
            String transcript,
            List<String> ocrTexts,
            List<String> evidenceFrames
    ) {
        public VideoSegment {
            if (startMs < 0 || endMs < startMs || (endMs == startMs && transcript != null && !transcript.isBlank()))
                throw new IllegalArgumentException("invalid segment range");
            transcript = transcript == null ? "" : transcript.trim();
            ocrTexts = ocrTexts == null ? List.of() : List.copyOf(ocrTexts);
            evidenceFrames = evidenceFrames == null ? List.of() : List.copyOf(evidenceFrames);
        }
    }

    public String transcriptText() {
        return segments.stream()
                .map(VideoSegment::transcript)
                .filter(text -> !text.isBlank())
                .collect(java.util.stream.Collectors.joining("\n"));
    }
}
