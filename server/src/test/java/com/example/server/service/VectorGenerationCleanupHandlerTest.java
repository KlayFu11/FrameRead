package com.example.server.service;

import com.example.server.dto.RetrievalBinding;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class VectorGenerationCleanupHandlerTest {
    private final QdrantVectorStore vectors = mock(QdrantVectorStore.class);
    private final ObjectMapper json = new ObjectMapper();
    private final VectorGenerationCleanupHandler handler = new VectorGenerationCleanupHandler(vectors, json);
    private final RetrievalBinding binding = new RetrievalBinding(7L, "fixed-input", "rules-v1", "generation-1");

    @Test
    void disabledDependencyCannotReportSuccessfulCleanup() throws Exception {
        when(vectors.enabled()).thenReturn(false);

        var error = assertThrows(IllegalStateException.class,
                () -> handler.clean(7L, json.writeValueAsString(binding)));

        assertTrue(error.getMessage().contains("Qdrant"));
        verify(vectors, never()).deleteGeneration(any());
    }

    @Test
    void foreignMediaBindingIsRejectedBeforeAccessingVectorInfrastructure() throws Exception {
        assertThrows(IllegalArgumentException.class,
                () -> handler.clean(8L, json.writeValueAsString(binding)));

        verifyNoInteractions(vectors);
    }

    @Test
    void enabledDependencyDelegatesTheExactGeneration() throws Exception {
        when(vectors.enabled()).thenReturn(true);

        assertDoesNotThrow(() -> handler.clean(7L, json.writeValueAsString(binding)));

        verify(vectors).deleteGeneration(binding);
    }

    @Test
    void failedRemoteDeletionRemainsVisibleToTheDurableCleanupWorker() throws Exception {
        when(vectors.enabled()).thenReturn(true);
        var outage = new IllegalStateException("Qdrant unavailable");
        doThrow(outage).when(vectors).deleteGeneration(binding);

        assertSame(outage, assertThrows(IllegalStateException.class,
                () -> handler.clean(7L, json.writeValueAsString(binding))));
    }
}
