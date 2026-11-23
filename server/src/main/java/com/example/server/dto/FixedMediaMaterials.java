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

    public record TextMaterial(String kind, String language, String subtitleType, String precision,
                               String originalFormat, byte[] original, List<TextObservation> observations,
                               List<TrackAttempt> attempts) { }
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
