package com.example.server.dto;

import java.util.List;

/** 公开结果不包含输入指纹、内部对象键或构建授权。 */
public record EvidenceSearchResult(List<VideoEvidenceHit> hits, String retrievalMode, List<String> warnings) {
    public EvidenceSearchResult {
        hits = hits == null ? List.of() : List.copyOf(hits);
        retrievalMode = retrievalMode == null ? "KEYWORD" : retrievalMode;
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }
}
