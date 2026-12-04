package com.example.server.dto;

/** 检索数据只在同媒体、同输入、同兼容规则和同实际构建内可比较。 */
public record RetrievalBinding(Long mediaId, String fingerprint, String version, String generation) {
    public RetrievalBinding {
        if (mediaId == null || mediaId <= 0 || fingerprint == null || fingerprint.isBlank()
                || version == null || version.isBlank() || generation == null || generation.isBlank()) {
            throw new IllegalArgumentException("检索绑定不完整");
        }
    }
}
