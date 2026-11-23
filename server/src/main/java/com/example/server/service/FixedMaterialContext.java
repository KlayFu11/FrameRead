package com.example.server.service;

import com.example.server.dto.FixedMediaMaterials;
import com.example.server.dto.VideoContext;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** 构建和恢复使用同一份已采用表示，不重新清洗原文或推断时间。 */
public final class FixedMaterialContext {
    private FixedMaterialContext() { }

    public static VideoContext compose(String source, FixedMediaMaterials.TextMaterial text,
                                       List<FixedMediaMaterials.FrameMaterial> frames) {
        List<VideoContext.VideoSegment> segments = new ArrayList<>();
        if (text != null && text.observations() != null) {
            for (var observation : text.observations()) {
                if ("VALID".equals(observation.status()) && !observation.normalizedText().isBlank()) {
                    segments.add(new VideoContext.VideoSegment(observation.startMs(), observation.endMs(),
                            observation.normalizedText(), List.of(), List.of()));
                }
            }
        }
        for (var frame : frames) {
            List<String> words = "VALID".equals(frame.ocrStatus()) ? List.of(frame.ocrText()) : List.of();
            List<String> images = "AVAILABLE".equals(frame.objectStatus()) ? List.of(frame.objectUrl()) : List.of();
            if (!words.isEmpty() || !images.isEmpty()) {
                segments.add(new VideoContext.VideoSegment(frame.timestampMs(), frame.timestampMs(), "", words, images));
            }
        }
        segments.sort(Comparator.comparingLong(VideoContext.VideoSegment::startMs).thenComparingLong(VideoContext.VideoSegment::endMs));
        return new VideoContext(source, "", segments);
    }
}
