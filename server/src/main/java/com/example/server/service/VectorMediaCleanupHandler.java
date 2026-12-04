package com.example.server.service;

import org.springframework.stereotype.Component;

@Component
public class VectorMediaCleanupHandler implements MediaCleanupHandler {
    private final QdrantVectorStore vectors;

    public VectorMediaCleanupHandler(QdrantVectorStore vectors) {
        this.vectors = vectors;
    }

    @Override
    public String kind() { return "VECTOR"; }

    @Override
    public void clean(Long mediaId, String reference) {
        if (!String.valueOf(mediaId).equals(reference)) throw new IllegalArgumentException("向量清理引用不匹配媒体");
        vectors.deleteMedia(mediaId);
    }
}
