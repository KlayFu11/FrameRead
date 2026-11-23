package com.example.server.service;

import com.example.server.dto.RetrievalBinding;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

@Component
public class VectorGenerationCleanupHandler implements MediaCleanupHandler {
    private final QdrantVectorStore vectors;
    private final ObjectMapper json;

    public VectorGenerationCleanupHandler(QdrantVectorStore vectors, ObjectMapper json) {
        this.vectors = vectors; this.json = json;
    }

    @Override public String kind() { return "VECTOR_GENERATION"; }

    @Override public void clean(Long mediaId, String reference) {
        RetrievalBinding binding;
        try { binding = json.readValue(reference, RetrievalBinding.class); }
        catch (com.fasterxml.jackson.core.JsonProcessingException error) { throw new IllegalArgumentException("向量代次引用损坏", error); }
        if (!mediaId.equals(binding.mediaId())) throw new IllegalArgumentException("向量代次不属于当前媒体");
        if (!vectors.enabled()) throw new IllegalStateException("Qdrant 未启用，向量代次回收依赖不可用");
        vectors.deleteGeneration(binding);
    }
}
