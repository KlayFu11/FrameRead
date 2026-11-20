package com.example.server.dto;

public record MediaCleanupResource(String kind, String reference) {
    public MediaCleanupResource {
        if (kind == null || kind.isBlank() || reference == null || reference.isBlank()) {
            throw new IllegalArgumentException("清理资源类型与引用不能为空");
        }
    }
}
