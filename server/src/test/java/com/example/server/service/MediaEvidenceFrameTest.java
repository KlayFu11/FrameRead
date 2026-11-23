package com.example.server.service;

import com.example.server.dto.VideoContext;
import com.example.server.mapper.AgentCheckpointMapper;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.utils.MinioUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MediaEvidenceFrameTest {
    final MinioUtils objects = mock(MinioUtils.class);
    final MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
    final MediaService service = new MediaService(mock(MediaFileMapper.class), mock(StringRedisTemplate.class),
            objects, new ObjectMapper(), lifecycle, mock(MediaCleanupService.class),
            mock(AgentCheckpointMapper.class), mock(TaskEventService.class));
    final String own = "http://private-object-host/bucket/media/7/evidence-frames/test.jpg";
    final String foreign = "http://private-object-host/bucket/media/8/evidence-frames/test.jpg";
    final VideoContext context = new VideoContext("saved.mp4", "", List.of(
            new VideoContext.VideoSegment(5000, 5000, "", List.of("索引"), List.of(own, foreign))));

    @Test void frameReferenceIsOpaqueAndResolvesOnlyTheOwnedActualObject() throws Exception {
        when(objects.isEvidenceFrame(anyString())).thenReturn(true);
        when(objects.isManagedFile(own, "media/7/evidence-frames")).thenReturn(true);
        doAnswer(call -> {
            ((java.io.OutputStream) call.getArgument(1)).write(new byte[]{(byte) 0xff, (byte) 0xd8, 1, 2});
            return null;
        }).when(objects).copyManagedFileTo(eq(own), any());
        var refs = service.evidenceFrameReferences(7L, context, 0, 10000);
        assertEquals(1, refs.size());
        assertFalse(refs.getFirst().contains("private-object-host"));
        assertFalse(refs.getFirst().contains("evidence-frames"));
        String id = refs.getFirst().substring(refs.getFirst().indexOf("&frame=") + 7);
        assertArrayEquals(new byte[]{(byte) 0xff, (byte) 0xd8, 1, 2}, service.readEvidenceFrame(7L, context, id));
        String foreignId = FixedMaterialFingerprint.sha256(foreign.getBytes(StandardCharsets.UTF_8));
        assertThrows(java.util.NoSuchElementException.class, () -> service.readEvidenceFrame(7L, context, foreignId));
        verify(objects, never()).copyManagedFileTo(eq(foreign), any());
    }

    @Test void deletedMediaCannotSignOrReadAFrame() {
        when(lifecycle.requireActive(7L)).thenThrow(new java.util.NoSuchElementException("已删除"));
        assertThrows(java.util.NoSuchElementException.class,
                () -> service.evidenceFrameReferences(7L, context, 0, 10000));
        assertThrows(java.util.NoSuchElementException.class,
                () -> service.readEvidenceFrame(7L, context, "a".repeat(64)));
        verifyNoInteractions(objects);
    }
}
