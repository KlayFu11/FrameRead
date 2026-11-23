package com.example.server.dto;

import java.util.List;

/** MySQL 发布本地快照；向量状态不改变快照的实际内容和身份。 */
public record RetrievalSnapshot(RetrievalBinding binding, List<VideoChunk> chunks,
                                boolean vectorReady, String vectorStatus) {
    public RetrievalSnapshot {
        if (binding == null) throw new IllegalArgumentException("检索快照缺少绑定");
        chunks = chunks == null ? List.of() : List.copyOf(chunks);
        vectorStatus = vectorStatus == null ? "LOCAL_ONLY" : vectorStatus;
    }
}
