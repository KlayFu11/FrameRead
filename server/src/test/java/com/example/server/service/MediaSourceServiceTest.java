package com.example.server.service;

import com.example.server.dto.MediaSourceSummary;
import com.example.server.entity.MediaFile;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MediaSourceServiceTest {
    @Test void sourceReadsOnlyCommittedSafeAdoptionFields() throws Exception {
        MediaService media = mock(MediaService.class);
        MediaFile row = new MediaFile(); row.setId(7L); row.setSourceType("LOCAL_UPLOAD");
        row.setFixedMaterialsFingerprint("private-fingerprint");
        row.setFixedMaterialsAdoption("{\"kind\":\"SUBTITLE\",\"language\":\"zh\",\"subtitleType\":\"MANUAL\",\"precision\":\"CUE\",\"diagnostic\":\"已采用有效平台字幕\",\"objectName\":\"private-object\"}");
        when(media.requireOwnedMedia(7L, 3L)).thenReturn(row);
        ObjectMapper json = new ObjectMapper();
        MediaSourceSummary summary = new MediaSourceService(media, json).read(7L, 3L);
        assertEquals("FIXED", summary.adoptionState()); assertEquals("SUBTITLE", summary.textSourceKind());
        assertEquals("zh", summary.language()); assertEquals("MANUAL", summary.subtitleType());
        assertEquals("CUE", summary.timePrecision());
        assertEquals("已采用有效平台字幕", summary.diagnostic());
        String publicJson = json.writeValueAsString(summary);
        assertFalse(publicJson.contains("private-fingerprint")); assertFalse(publicJson.contains("private-object"));
        verify(media).requireOwnedMedia(7L, 3L); verifyNoMoreInteractions(media);
    }

    @Test void unauthorizedReadDoesNotParseAdoptionOrFetchMaterials() {
        MediaService media = mock(MediaService.class);
        when(media.requireOwnedMedia(7L, 4L)).thenThrow(new SecurityException("foreign"));
        assertThrows(SecurityException.class, () -> new MediaSourceService(media, new ObjectMapper()).read(7L, 4L));
    }
}
