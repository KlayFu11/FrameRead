package com.example.server.service.source;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.time.Instant;

/** 固定工程执行入口；测试替身只替代外部下载工具，不绕过来源成员核对。 */
public interface SourceExecutor {
    JsonNode inspect(String url, Path directory, Instant deadline);
    default JsonNode inspectSubtitles(String url, Path directory, Instant deadline) {
        throw new UnsupportedOperationException("Subtitle metadata is not supported by this source executor");
    }
    ToolDownload download(String url, Path directory, Instant deadline);
    boolean executionSettled(Path directory);

    record ToolDownload(Path file, JsonNode metadata) { }
}
