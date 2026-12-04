package com.example.server.service;

import com.example.server.dto.FixedMediaMaterials;
import com.example.server.entity.MediaFile;
import com.example.server.service.source.SourceIdentity;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * 跨媒体复用只比较内容与处理规则，不把用户、媒体或来源身份带入内容键。
 * 指纹仍由 C-V 按目标来源身份计算，本类只回答“两份材料是否可视为同一份输入”。
 */
final class FixedMaterialReuseIdentity {
    private FixedMaterialReuseIdentity() { }

    static String contentKey(FixedMediaMaterials material) {
        if (material == null) return null;
        try {
            var bytes = new ByteArrayOutputStream();
            var output = new DataOutputStream(bytes);
            field(output, material.schemaVersion());
            field(output, material.normalizationVersion());
            field(output, material.contextVersion());
            FixedMediaMaterials.TextMaterial text = material.text();
            output.writeBoolean(text != null);
            if (text != null) {
                field(output, text.kind());
                field(output, text.language());
                field(output, text.subtitleType());
                field(output, text.precision());
                field(output, text.originalFormat());
                field(output, text.original() == null ? null : FixedMaterialFingerprint.sha256(text.original()));
                List<FixedMediaMaterials.TextObservation> observations = text.observations() == null
                        ? List.of() : text.observations();
                output.writeInt(observations.size());
                for (var observation : observations) {
                    if (observation == null) { output.writeBoolean(false); continue; }
                    output.writeBoolean(true);
                    output.writeLong(observation.startMs());
                    output.writeLong(observation.endMs());
                    field(output, observation.rawText());
                    field(output, observation.normalizedText());
                    field(output, observation.precision());
                    field(output, observation.status());
                }
                writeProcessing(output, text.processing());
                List<String> adoptedTracks = adoptedTrackIds(text);
                output.writeInt(adoptedTracks.size());
                for (String trackId : adoptedTracks) field(output, trackId);
            }
            List<FixedMediaMaterials.FrameMaterial> frames = material.frames() == null ? List.of() : material.frames();
            output.writeInt(frames.size());
            for (var frame : frames) {
                if (frame == null) { output.writeBoolean(false); continue; }
                output.writeBoolean(true);
                output.writeLong(frame.timestampMs());
                field(output, frame.sha256());
                field(output, frame.ocrText());
                field(output, frame.ocrStatus());
                field(output, frame.objectStatus());
                field(output, frame.precision());
            }
            return FixedMaterialFingerprint.sha256(bytes.toByteArray());
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("材料内容键编码失败", failure);
        }
    }

    /** 平台字幕按实际采用轨道、原文摘要和观察逐项等价才可整份复用。 */
    static boolean equivalentText(FixedMediaMaterials.TextMaterial source,
                                  FixedMediaMaterials.TextMaterial target) {
        if (source == null || target == null) return false;
        if (!equalsText(source.kind(), target.kind())
                || !equalsText(source.language(), target.language())
                || !equalsText(source.subtitleType(), target.subtitleType())
                || !equalsText(source.precision(), target.precision())) return false;
        if ("SUBTITLE".equals(source.kind())) {
            if (!usableSubtitle(source) || !usableSubtitle(target)
                    || !adoptedTrackIds(source).equals(adoptedTrackIds(target))) return false;
            String sourceOriginal = source.original() == null ? null : FixedMaterialFingerprint.sha256(source.original());
            String targetOriginal = target.original() == null ? null : FixedMaterialFingerprint.sha256(target.original());
            return equalsText(sourceOriginal, targetOriginal)
                    && equalObservations(source.observations(), target.observations());
        }
        return "ASR".equals(source.kind()) && completeAsr(source) && completeAsr(target)
                && equivalentProcessing(source, target);
    }

    /** 完整 ASR 才能作为跨媒体转写依据；处理条件相同才允许跳过本次转写。 */
    static boolean completeAsr(FixedMediaMaterials.TextMaterial text) {
        if (text == null || !"ASR".equals(text.kind())) return false;
        FixedMediaMaterials.TextProcessing processing = text.processing();
        return processing != null && "COMPLETE".equals(processing.integrity())
                // 空模型名表示供应商默认模型；null 则说明旧材料没有保存该事实。
                && nonBlank(processing.provider()) && processing.model() != null
                && nonBlank(processing.configDigest()) && nonBlank(processing.segmentRule())
                && usableAsrObservations(text.observations());
    }

    static boolean equivalentProcessing(FixedMediaMaterials.TextMaterial source,
                                        FixedMediaMaterials.TextMaterial target) {
        return equivalentProcessing(source == null ? null : source.processing(),
                target == null ? null : target.processing());
    }

    static boolean equivalentProcessing(FixedMediaMaterials.TextProcessing a,
                                        FixedMediaMaterials.TextProcessing b) {
        if (a == null || b == null) return false;
        return equalsText(a.provider(), b.provider())
                && equalsText(a.model(), b.model())
                && equalsText(a.configDigest(), b.configDigest())
                && equalsText(a.segmentRule(), b.segmentRule());
    }

    static boolean equalObservations(List<FixedMediaMaterials.TextObservation> left,
                                     List<FixedMediaMaterials.TextObservation> right) {
        if (left == null || right == null || left.size() != right.size()) return false;
        for (int i = 0; i < left.size(); i++) {
            var a = left.get(i);
            var b = right.get(i);
            if (a == null || b == null || a.startMs() != b.startMs() || a.endMs() != b.endMs()) return false;
            if (!equalsText(a.rawText(), b.rawText()) || !equalsText(a.normalizedText(), b.normalizedText())
                    || !equalsText(a.precision(), b.precision()) || !equalsText(a.status(), b.status())) return false;
        }
        return true;
    }

    static List<String> adoptedTrackIds(FixedMediaMaterials.TextMaterial text) {
        if (text == null || text.attempts() == null) return List.of();
        return text.attempts().stream()
                .filter(attempt -> attempt != null && "ADOPTED".equals(attempt.outcome()))
                .map(FixedMediaMaterials.TrackAttempt::trackId)
                .toList();
    }

    /**
     * 固定材料之间只以实际字节摘要作为同源基础；同一可识别平台下再拒绝已知的分 P/成员冲突。
     * 平台不同仍可复用同一实际文件，LOCAL 与平台来源也不因 URL 身份不同而互相排斥。
     */
    static boolean compatibleInputs(FixedMediaMaterials.InputIdentity source,
                                    FixedMediaMaterials.InputIdentity target) {
        if (source == null || target == null
                || !nonBlank(source.sourceSha256()) || !nonBlank(target.sourceSha256())
                || !Objects.equals(source.sourceSha256(), target.sourceSha256())) return false;
        if (legacy(source.platform()) || legacy(target.platform())) return false;
        String sourcePlatform = normalized(source.platform());
        String targetPlatform = normalized(target.platform());
        if (sourcePlatform == null || targetPlatform == null) return false;
        if (!sourcePlatform.equals(targetPlatform)) return true;
        if (source.part() != null && target.part() != null && !source.part().equals(target.part())) return false;
        return !nonBlank(source.memberId()) || !nonBlank(target.memberId())
                || Objects.equals(source.memberId(), target.memberId());
    }

    /** ReportReuseService 使用的同义入口，保持跨模块 identity seam 单一实现。 */
    /** 从持久媒体行恢复可比较的来源身份；缺少来源证明按不可复用处理。 */
    static FixedMediaMaterials.InputIdentity readInputIdentity(MediaFile media, ObjectMapper json) {
        if (media == null || !nonBlank(media.getSourceSha256()) || !usableSourceType(media.getSourceType())) return null;
        String payload = media.getSourceIdentity();
        if (!nonBlank(payload)) {
            String sourceType = normalized(media.getSourceType());
            return "LOCAL".equals(sourceType)
                    ? new FixedMediaMaterials.InputIdentity(media.getSourceSha256(), sourceType, null, null, null) : null;
        }
        try {
            SourceIdentity identity = json.readValue(payload, SourceIdentity.class);
            if (identity == null) return null;
            if (nonBlank(identity.sourceType()) && !identity.sourceType().equalsIgnoreCase(media.getSourceType())) return null;
            if (nonBlank(identity.sourceType()) && nonBlank(identity.platform())
                    && !identity.sourceType().equalsIgnoreCase(identity.platform())) return null;
            String platform = nonBlank(identity.platform()) ? identity.platform() : identity.sourceType();
            platform = normalized(platform);
            if (platform == null || legacy(platform)) return null;
            return new FixedMediaMaterials.InputIdentity(media.getSourceSha256(), platform,
                    identity.videoId(), identity.part(), identity.memberId());
        } catch (JsonProcessingException | RuntimeException invalid) {
            return null;
        }
    }

    static boolean usableSourceType(String sourceType) {
        return sourceType != null && !sourceType.isBlank() && !legacy(sourceType);
    }

    static boolean usableSubtitle(FixedMediaMaterials.TextMaterial text) {
        return text != null && "SUBTITLE".equals(text.kind())
                && text.original() != null && text.original().length > 0
                && usableObservations(text.observations());
    }

    private static boolean usableAsrObservations(List<FixedMediaMaterials.TextObservation> observations) {
        if (observations == null || observations.isEmpty()) return false;
        boolean usable = false;
        for (FixedMediaMaterials.TextObservation observation : observations) {
            if (observation == null || !("VALID".equals(observation.status())
                    || "EMPTY".equals(observation.status()))) return false;
            if ("VALID".equals(observation.status()) && nonBlank(observation.normalizedText())) usable = true;
        }
        return usable;
    }

    private static boolean usableObservations(List<FixedMediaMaterials.TextObservation> observations) {
        if (observations == null || observations.isEmpty()) return false;
        boolean usable = false;
        for (FixedMediaMaterials.TextObservation observation : observations) {
            if (observation == null || !"VALID".equals(observation.status())) return false;
            if (nonBlank(observation.normalizedText())) usable = true;
        }
        return usable;
    }

    private static boolean nonBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static boolean legacy(String value) {
        return "LEGACY_UNKNOWN".equalsIgnoreCase(value == null ? null : value.trim());
    }

    private static String normalized(String value) {
        return nonBlank(value) ? value.trim().toUpperCase(Locale.ROOT) : null;
    }

    /** 源画面必须完整可读，才允许整份复制；缺失对象按正常处理重建。 */
    static boolean completeFrames(List<FixedMediaMaterials.FrameMaterial> frames) {
        if (frames == null || frames.isEmpty()) return false;
        return frames.stream().allMatch(frame -> frame != null
                && "AVAILABLE".equals(frame.objectStatus())
                && frame.sha256() != null && frame.objectUrl() != null);
    }

    private static void writeProcessing(DataOutputStream output,
                                        FixedMediaMaterials.TextProcessing processing) throws java.io.IOException {
        output.writeBoolean(processing != null);
        if (processing == null) return;
        field(output, processing.provider());
        field(output, processing.model());
        field(output, processing.configDigest());
        field(output, processing.segmentRule());
        field(output, processing.integrity());
    }

    private static boolean equalsText(String left, String right) {
        return left == null ? right == null : left.equals(right);
    }

    private static void field(DataOutputStream output, String value) throws java.io.IOException {
        if (value == null) { output.writeInt(-1); return; }
        byte[] encoded = value.getBytes(StandardCharsets.UTF_8);
        output.writeInt(encoded.length);
        output.write(encoded);
    }
}
