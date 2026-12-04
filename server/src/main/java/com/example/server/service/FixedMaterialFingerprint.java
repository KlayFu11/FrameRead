package com.example.server.service;

import com.example.server.dto.FixedMediaMaterials;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

public final class FixedMaterialFingerprint {
    private FixedMaterialFingerprint() { }

    public static String calculate(FixedMediaMaterials material) {
        if (material == null) throw new IllegalArgumentException("fixed materials are required");
        if ("s4-v1".equals(material.schemaVersion())) return calculateV1(material);
        return calculateV2(material);
    }

    /** 保留已提交 s4-v1 快照的校验编码；新材料使用 calculateV2。 */
    private static String calculateV1(FixedMediaMaterials material) {
        try {
            var bytes = new ByteArrayOutputStream();
            var output = new DataOutputStream(bytes);
            field(output, material.schemaVersion());
            field(output, material.normalizationVersion());
            field(output, material.contextVersion());
            var observations = material.text() == null || material.text().observations() == null
                    ? java.util.List.<FixedMediaMaterials.TextObservation>of() : material.text().observations();
            var adopted = observations.stream().filter(o -> o != null && "VALID".equals(o.status())
                    && o.normalizedText() != null && !o.normalizedText().isBlank()).toList();
            output.writeInt(adopted.size());
            for (var observation : adopted) {
                output.writeLong(observation.startMs());
                output.writeLong(observation.endMs());
                field(output, observation.normalizedText());
                field(output, observation.precision());
            }
            var frames = material.frames().stream().filter(f -> f != null && "AVAILABLE".equals(f.objectStatus())
                    || (f != null && "VALID".equals(f.ocrStatus()) && f.ocrText() != null && !f.ocrText().isBlank())).toList();
            output.writeInt(frames.size());
            for (var frame : frames) {
                output.writeLong(frame.timestampMs());
                field(output, "AVAILABLE".equals(frame.objectStatus()) ? frame.sha256() : null);
                field(output, "VALID".equals(frame.ocrStatus()) ? frame.ocrText() : null);
            }
            return sha256(bytes.toByteArray());
        } catch (java.io.IOException failure) { throw new IllegalStateException(failure); }
    }

    private static String calculateV2(FixedMediaMaterials material) {
        try {
            var bytes = new ByteArrayOutputStream();
            var output = new DataOutputStream(bytes);
            field(output, material.schemaVersion());
            field(output, material.normalizationVersion());
            field(output, material.contextVersion());

            FixedMediaMaterials.InputIdentity identity = material.inputIdentity();
            output.writeBoolean(identity != null);
            if (identity != null) {
                field(output, identity.sourceSha256());
                field(output, identity.platform());
                field(output, identity.videoId());
                output.writeBoolean(identity.part() != null);
                if (identity.part() != null) output.writeInt(identity.part());
                field(output, identity.memberId());
            }

            FixedMediaMaterials.TextMaterial text = material.text();
            output.writeBoolean(text != null);
            if (text != null) {
                field(output, text.kind());
                field(output, text.language());
                field(output, text.subtitleType());
                field(output, text.precision());
                field(output, text.originalFormat());
                field(output, text.original() == null ? null : sha256(text.original()));

                var observations = text.observations() == null
                        ? java.util.List.<FixedMediaMaterials.TextObservation>of() : text.observations();
                output.writeInt(observations.size());
                for (var observation : observations) {
                    output.writeBoolean(observation != null);
                    if (observation == null) continue;
                    output.writeLong(observation.startMs());
                    output.writeLong(observation.endMs());
                    field(output, observation.rawText());
                    field(output, observation.normalizedText());
                    field(output, observation.precision());
                    field(output, observation.status());
                }

                var adoptedTracks = text.attempts() == null ? java.util.List.<FixedMediaMaterials.TrackAttempt>of()
                        : text.attempts().stream()
                        .filter(attempt -> attempt != null && "ADOPTED".equals(attempt.outcome())).toList();
                output.writeInt(adoptedTracks.size());
                for (var attempt : adoptedTracks) field(output, attempt.trackId());
            }

            var frames = material.frames().stream().filter(f -> f != null && ("AVAILABLE".equals(f.objectStatus())
                    || ("VALID".equals(f.ocrStatus()) && f.ocrText() != null && !f.ocrText().isBlank()))).toList();
            output.writeInt(frames.size());
            for (var frame : frames) {
                output.writeBoolean(frame != null);
                if (frame == null) continue;
                output.writeLong(frame.timestampMs());
                field(output, "AVAILABLE".equals(frame.objectStatus()) ? frame.sha256() : null);
                field(output, "VALID".equals(frame.ocrStatus()) ? frame.ocrText() : null);
                field(output, frame.ocrStatus());
                field(output, frame.objectStatus());
            }
            return sha256(bytes.toByteArray());
        } catch (java.io.IOException failure) { throw new IllegalStateException(failure); }
    }

    public static String sha256(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException failure) { throw new IllegalStateException(failure); }
    }

    private static void field(DataOutputStream output, String value) throws java.io.IOException {
        if (value == null) { output.writeInt(-1); return; }
        byte[] encoded = value.getBytes(StandardCharsets.UTF_8);
        output.writeInt(encoded.length);
        output.write(encoded);
    }
}
