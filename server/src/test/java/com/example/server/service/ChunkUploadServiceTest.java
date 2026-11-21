package com.example.server.service;

import com.example.server.config.UploadProperties;
import com.example.server.entity.MediaFile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import java.util.NoSuchElementException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChunkUploadServiceTest {
    private static final String ID = "1bd4f411-f4d2-4e4b-8b6e-07e032ae3bd2";
    private final UploadSessionStore store = mock(UploadSessionStore.class);
    private final UploadObjectStore objects = mock(UploadObjectStore.class);
    private final MediaService media = mock(MediaService.class);
    private ChunkUploadService service;

    @BeforeEach void setup() throws Exception { service = new ChunkUploadService(store, objects, media, new UploadProperties()); }
    @AfterEach void cleanup() throws Exception { service.close(); }

    @Test void completionReceiptPreventsLatePutsAndKeepsOwnershipAndTombstones() throws Exception {
        MediaFile row = new MediaFile(); row.setId(42L); row.setUserId(7L);
        when(store.binding(ID)).thenReturn(row);
        when(media.requireOwnedMedia(42L, 7L)).thenReturn(row);
        when(media.requireOwnedMedia(42L, 8L)).thenThrow(new SecurityException("not owned"));
        assertTrue(service.status(ID, 7L).completed());
        assertSame(row, service.complete(ID, 7L));
        service.uploadChunk(ID, 0, 2, new MockMultipartFile("file", new byte[]{1}), 7L);
        assertThrows(SecurityException.class, () -> service.status(ID, 8L));
        when(media.requireOwnedMedia(42L, 7L)).thenThrow(new NoSuchElementException("deleted"));
        assertThrows(NoSuchElementException.class, () -> service.complete(ID, 7L));
        assertThrows(NoSuchElementException.class, () -> service.status(ID, 7L));
        verifyNoInteractions(objects);
        verify(store, never()).locked(anyString(), any(), any());
    }

    @Test void publicCallsRequireAuthenticatedIdentityBeforeAccessingStore() {
        assertThrows(SecurityException.class, () -> service.initialize("a.mp4", 1, null));
        assertThrows(SecurityException.class, () -> service.status(ID, null));
        assertThrows(SecurityException.class, () -> service.complete(ID, null));
        verifyNoInteractions(store, objects);
    }

    @Test void uploadBoundsRejectExcessChunksAndOversizedOrEmptyPartsBeforeObjectIo() throws Exception {
        when(media.normalizeVideoFilename("boundary.mp4")).thenReturn("boundary.mp4");
        when(store.initialize("boundary.mp4", 410, 7L)).thenReturn(ID);
        assertEquals(ID, service.initialize("boundary.mp4", 410, 7L));
        for (int total : new int[]{-1, 0, 411}) {
            assertThrows(IllegalArgumentException.class, () -> service.initialize("boundary.mp4", total, 7L));
        }
        assertThrows(IllegalArgumentException.class, () -> service.uploadChunk(ID, 0, 1,
                new MockMultipartFile("file", new byte[5 * 1024 * 1024 + 1]), 7L));
        assertThrows(IllegalArgumentException.class, () -> service.uploadChunk(ID, 0, 1,
                new MockMultipartFile("file", new byte[0]), 7L));
        verifyNoInteractions(objects);
        verify(store, never()).locked(anyString(), any(), any());
    }
}
