package com.example.server.dto;

import java.util.List;

/** 固定时保存实际采用结果，恢复不得重跑当前清洗规则或供应方。 */
public record FixedMediaMaterials(
        String schemaVersion, String fingerprint, String normalizationVersion, String contextVersion,
        TextMaterial text, List<FrameMaterial> frames, VideoContext context, InputIdentity inputIdentity) {
    /** 兼容已有固定材料载荷，旧材料没有可比对的来源成员身份。 */
    public FixedMediaMaterials(String schemaVersion, String fingerprint, String normalizationVersion,
                               String contextVersion, TextMaterial text, List<FrameMaterial> frames,
                               VideoContext context) {
        this(schemaVersion, fingerprint, normalizationVersion, contextVersion, text, frames, context, null);
    }

    public FixedMediaMaterials {
        frames = frames == null ? List.of() : List.copyOf(frames);
    }

    public record InputIdentity(String sourceSha256, String platform, String videoId,
                                Integer part, String memberId) { }

    /**
     * S9 起的文本处理条件。平台字幕沿用既有字段；ASR 额外保存供应方、模型、有效配置摘要、
     * 分段规则和分片完整性，跨媒体复用先核对这些事实再决定是否跳过转写。
     */
    public record TextProcessing(String provider, String model, String configDigest,
                                 String segmentRule, String integrity) { }

    public record TextMaterial(String kind, String language, String subtitleType, String precision,
                               String originalFormat, byte[] original, List<TextObservation> observations,
                               List<TrackAttempt> attempts, TextProcessing processing) {
        /** 兼容 S4 材料载荷：缺少处理条件时不能作为跨媒体 ASR 复用依据。 */
        public TextMaterial(String kind, String language, String subtitleType, String precision,
                            String originalFormat, byte[] original, List<TextObservation> observations,
                            List<TrackAttempt> attempts) {
            this(kind, language, subtitleType, precision, originalFormat, original, observations, attempts, null);
        }
    }
    public record TextObservation(long startMs, long endMs, String rawText, String normalizedText,
                                   String precision, String status) { }
    public record TrackAttempt(String trackId, String outcome, String reason) {
        /** 兼容旧材料和现有来源选择调用方。 */
        public TrackAttempt(String trackId, String outcome) {
            this(trackId, outcome, null);
        }
    }
    public record FrameMaterial(long timestampMs, String sha256, String ocrText, String ocrStatus,
                                 String objectUrl, String objectStatus, String precision) {
        /** 生产帧使用真实 PTS；旧固定材料载荷没有精度字段时按该默认值解释。 */
        public FrameMaterial(long timestampMs, String sha256, String ocrText, String ocrStatus,
                             String objectUrl, String objectStatus) {
            this(timestampMs, sha256, ocrText, ocrStatus, objectUrl, objectStatus, "FRAME_PTS");
        }

        public FrameMaterial {
            precision = precision == null || precision.isBlank() ? "FRAME_PTS" : precision;
        }
    }
}
