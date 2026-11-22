package com.example.server.service;

import com.example.server.config.UrlImportProperties;
import com.example.server.exception.SourceException;
import com.example.server.service.source.SourceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class UrlImportServiceFailureTest {
    @Test
    void databaseLossAfterPreparationStillHasThePersistenceStage() {
        UrlImportStore store = mock(UrlImportStore.class);
        var operation = new UrlImportStore.Preparation();
        operation.id = "72bed608-7730-46b5-8496-af9cd4eb516d";
        operation.deadline = System.currentTimeMillis() + 30_000;
        when(store.begin(31L)).thenReturn(operation);
        when(store.directory(operation)).thenReturn(java.nio.file.Path.of(System.getProperty("java.io.tmpdir")));
        doThrow(new DataAccessResourceFailureException("injected state-write loss")).when(store).fetchStarted(operation.id);
        var ingest = new UrlImportService(mock(SourceService.class), store, mock(UrlImportObjectStore.class),
                mock(UrlImportCleanupService.class), mock(MediaService.class), new UrlImportProperties(), new ObjectMapper());
        SourceException error = assertThrows(SourceException.class,
                () -> ingest.ingest("https://youtu.be/BaW_jenozKc", 31L));
        assertEquals("SOURCE_PERSISTENCE_FAILED", error.reason());
        assertEquals("PERSISTENCE", error.stage());
    }

    @Test
    void unavailablePreparationDatabaseHasTheStablePersistenceFailure() {
        UrlImportStore store = mock(UrlImportStore.class);
        when(store.begin(31L)).thenThrow(new DataAccessResourceFailureException("injected database loss"));
        var ingest = new UrlImportService(mock(SourceService.class), store, mock(UrlImportObjectStore.class),
                mock(UrlImportCleanupService.class), mock(MediaService.class), new UrlImportProperties(), new ObjectMapper());
        SourceException error = assertThrows(SourceException.class,
                () -> ingest.ingest("https://youtu.be/BaW_jenozKc", 31L));
        assertEquals("SOURCE_PERSISTENCE_FAILED", error.reason());
        assertEquals("PERSISTENCE", error.stage());
    }
}
