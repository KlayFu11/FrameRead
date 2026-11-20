package com.example.server.service;

import com.example.server.dto.MediaCleanupResource;
import com.example.server.dto.VideoChunk;
import com.example.server.utils.DeepSeekUtils;
import com.example.server.utils.EmbeddingUtils;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.NoSuchElementException;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class VideoEvidenceResourceTest {
    @Test
    void deletedMediaCannotStartAVectorWrite() {
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        QdrantVectorStore vectors = mock(QdrantVectorStore.class);
        when(lifecycle.reserveResource(eq(7L), any(), any())).thenThrow(new NoSuchElementException("文件不存在"));
        VideoEvidenceRetrievalService service = service(vectors, lifecycle);
        assertThrows(NoSuchElementException.class, () -> service.index(7L, chunks()));
        verifyNoInteractions(vectors);
    }

    @Test
    void failedVectorWriteStillSettlesTheDurableCleanupReference() {
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        QdrantVectorStore vectors = mock(QdrantVectorStore.class);
        when(lifecycle.reserveResource(7L, new MediaCleanupResource("VECTOR", "7"), Duration.ofSeconds(120)))
                .thenReturn("operation");
        doThrow(new IllegalStateException("offline")).when(vectors).upsert(eq(7L), any());
        service(vectors, lifecycle).index(7L, chunks());
        var order = inOrder(lifecycle, vectors);
        order.verify(lifecycle).reserveResource(7L, new MediaCleanupResource("VECTOR", "7"), Duration.ofSeconds(120));
        order.verify(vectors).upsert(eq(7L), any());
        order.verify(lifecycle).settleResource(7L, "operation");
    }

    @Test
    void failureToPersistSettlementStopsAnalysisInsteadOfSilentlyFallingBack() {
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        QdrantVectorStore vectors = mock(QdrantVectorStore.class);
        when(lifecycle.reserveResource(eq(7L), any(), any())).thenReturn("operation");
        doThrow(new IllegalStateException("database unavailable")).when(lifecycle).settleResource(7L, "operation");
        assertThrows(IllegalStateException.class, () -> service(vectors, lifecycle).index(7L, chunks()));
    }

    private VideoEvidenceRetrievalService service(QdrantVectorStore vectors, MediaLifecycleService lifecycle) {
        return new VideoEvidenceRetrievalService(mock(DeepSeekUtils.class), mock(EmbeddingUtils.class), vectors,
                mock(AgentTelemetry.class), lifecycle);
    }

    private List<VideoChunk> chunks() {
        return List.of(new VideoChunk(0, 60_000, "evidence", List.of(), List.of(), List.of(1.0, 0.0)));
    }
}
