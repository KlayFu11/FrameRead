package com.example.server.service;

import com.example.server.entity.MediaFile;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.mapper.AgentCheckpointMapper;
import com.example.server.dto.MediaCleanupResource;
import com.example.server.dto.VideoContext;
import com.example.server.utils.MinioUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MediaServiceTest {
    @Test
    void deletedMediaCannotRecreateThePersistentContentHashCache() {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        MediaFile row = new MediaFile(); row.setId(42L); row.setDeleted(true);
        when(mapper.lockById(42L)).thenReturn(row);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ObjectMapper json = new ObjectMapper();
        MediaLifecycleService lifecycle = new MediaLifecycleService(mapper,
                mock(PlatformTransactionManager.class), json);
        MediaService service = new MediaService(mapper, redis, mock(MinioUtils.class), json,
                lifecycle, mock(MediaCleanupService.class), mock(AgentCheckpointMapper.class), mock(TaskEventService.class));

        service.rememberContentHash(42L, "old-content-hash");

        verifyNoInteractions(redis);
    }

    @Test
    void lateContentHashCacheWriteReopensCleanupAfterDeletion() {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        MediaFile row = new MediaFile(); row.setId(42L);
        when(mapper.lockById(42L)).thenReturn(row);
        when(mapper.saveLifecycle(any(), anyLong())).thenReturn(1);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        ObjectMapper json = new ObjectMapper();
        MediaLifecycleService lifecycle = new MediaLifecycleService(mapper,
                mock(PlatformTransactionManager.class), json);
        doAnswer(call -> {
            assertFalse(lifecycle.manifest(row).items.getFirst().settled);
            row.setDeleted(true);
            row.setCleanupStatus("DONE");
            return null;
        }).when(values).set("media:md5:42", "old-content-hash");
        MediaService service = new MediaService(mapper, redis, mock(MinioUtils.class), json,
                lifecycle, mock(MediaCleanupService.class), mock(AgentCheckpointMapper.class), mock(TaskEventService.class));

        service.rememberContentHash(42L, "old-content-hash");

        verify(values).set("media:md5:42", "old-content-hash");
        assertEquals("PENDING", row.getCleanupStatus());
        var item = lifecycle.manifest(row).items.getFirst();
        assertEquals("RUNTIME_REDIS", item.resource.kind());
        assertTrue(item.settled);
        assertFalse(item.done);
    }

    @Test
    void deletionPreservesLegacyFrameReferencesAndOnlyCleansProvablyOwnedFrames() throws Exception {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        AgentCheckpointMapper checkpoints = mock(AgentCheckpointMapper.class);
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        MinioUtils minio = mock(MinioUtils.class);
        String owned = "http://minio/media/media/42/evidence-frames/a.jpg";
        String historical = "http://minio/media/evidence-frames/legacy.jpg";
        String otherMedia = "http://minio/media/media/43/evidence-frames/shared.jpg";
        String timestamp = "http://minio/media/original.mp4#timestampMs=0";
        ObjectMapper json = new ObjectMapper();
        VideoContext context = new VideoContext("video", "", List.of(new VideoContext.VideoSegment(
                0, 1000, "", List.of(), List.of(owned, historical, otherMedia, timestamp))));
        when(checkpoints.findPayload(42L, "media:context")).thenReturn(json.writeValueAsString(context));
        when(minio.isManagedFile(owned, "media/42/evidence-frames")).thenReturn(true);
        MediaFile row = new MediaFile(); row.setId(42L); row.setUserId(7L);
        when(mapper.lockById(42L)).thenReturn(row);
        List<MediaCleanupResource> recorded = new java.util.ArrayList<>();
        doAnswer(call -> {
            ((Runnable) call.getArgument(3)).run();
            recorded.addAll(call.getArgument(2));
            return null;
        }).when(lifecycle).markDeleted(eq(42L), eq(7L), anyCollection(), any(Runnable.class));
        MediaService service = new MediaService(mapper, mock(StringRedisTemplate.class), minio, json,
                lifecycle, mock(MediaCleanupService.class), checkpoints, mock(TaskEventService.class));

        service.deleteOwnedMedia(42L, 7L);

        assertTrue(recorded.contains(new MediaCleanupResource("OBJECT", owned)));
        assertTrue(recorded.contains(new MediaCleanupResource("RETAINED_UNKNOWN_OWNERSHIP", historical)));
        assertTrue(recorded.contains(new MediaCleanupResource("RETAINED_UNKNOWN_OWNERSHIP", otherMedia)));
        assertFalse(recorded.stream().anyMatch(resource -> resource.reference().equals(timestamp)));
        var order = inOrder(checkpoints);
        order.verify(checkpoints).findPayload(42L, "media:context");
        order.verify(checkpoints).deleteByMediaId(42L);
    }

    @Test
    void staleListCacheCannotExposeDeletedMediaWhenCacheInvalidationFailed() {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get("media:list:v3:user:7:generation")).thenReturn("old-generation");
        when(values.get("media:list:v3:user:7:old-generation")).thenReturn("[{\"id\":42,\"filename\":\"deleted.mp4\"}]");
        when(mapper.selectList(any())).thenReturn(List.of());
        MediaService service = new MediaService(mapper, redis, mock(MinioUtils.class), new ObjectMapper(),
                mock(MediaLifecycleService.class), mock(MediaCleanupService.class),
                mock(AgentCheckpointMapper.class), mock(TaskEventService.class));

        assertTrue(service.listByUser(7L).isEmpty());
    }

    @Test
    void deletionCommitsTheTombstoneAndClosesStreamsWithoutWaitingForExternalCleanup() {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get("media:list:v3:user:7:generation")).thenReturn("before");
        MediaLifecycleService lifecycle = mock(MediaLifecycleService.class);
        MediaCleanupService cleanup = mock(MediaCleanupService.class);
        AgentCheckpointMapper checkpointMapper = mock(AgentCheckpointMapper.class);
        TaskEventService events = mock(TaskEventService.class);
        MediaService service = new MediaService(mapper, redis, mock(MinioUtils.class),
                new ObjectMapper(), lifecycle, cleanup, checkpointMapper, events);
        MediaFile media = new MediaFile();
        media.setId(42L);
        media.setUserId(7L);
        when(mapper.selectById(42L)).thenReturn(media);
        when(mapper.lockById(42L)).thenReturn(media);
        doAnswer(call -> { ((Runnable) call.getArgument(3)).run(); return null; })
                .when(lifecycle).markDeleted(eq(42L), eq(7L), anyCollection(), any(Runnable.class));
        when(redis.delete(anyCollection())).thenThrow(new IllegalStateException("Redis unavailable"));

        assertDoesNotThrow(() -> service.deleteOwnedMedia(42L, 7L));

        var order = inOrder(lifecycle, checkpointMapper, events, cleanup);
        order.verify(lifecycle).markDeleted(eq(42L), eq(7L), anyCollection(), any(Runnable.class));
        order.verify(checkpointMapper).deleteByMediaId(42L);
        order.verify(events).closeMedia(42L);
        verifyNoInteractions(cleanup);
        verify(mapper, never()).deleteById(42L);
        verify(redis).delete("media:list:v3:user:7:before");
    }

    @Test
    void aListQueryFinishingAfterDeletionCannotRestoreTheOldCacheForFutureReaders() {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        Map<String, String> cache = new HashMap<>();
        when(values.get(anyString())).thenAnswer(call -> cache.get(call.getArgument(0)));
        when(values.setIfAbsent(anyString(), anyString()))
                .thenAnswer(call -> cache.putIfAbsent(call.getArgument(0), call.getArgument(1)) == null);
        doAnswer(call -> { cache.put(call.getArgument(0), call.getArgument(1)); return null; })
                .when(values).set(anyString(), anyString());
        doAnswer(call -> { cache.put(call.getArgument(0), call.getArgument(1)); return null; })
                .when(values).set(anyString(), anyString(), anyLong(), any(TimeUnit.class));
        when(redis.delete(anyString())).thenAnswer(call -> cache.remove(call.getArgument(0)) != null);
        MediaService service = new MediaService(mapper, redis, mock(MinioUtils.class), new ObjectMapper(),
                mock(MediaLifecycleService.class), mock(MediaCleanupService.class),
                mock(AgentCheckpointMapper.class), mock(TaskEventService.class));
        MediaFile deleted = new MediaFile(); deleted.setId(42L);
        when(mapper.selectList(any())).thenAnswer(call -> {
            service.invalidateUserList(7L);
            return List.of(deleted); // Snapshot was read just before the delete committed.
        }).thenReturn(List.of());

        assertEquals(1, service.listByUser(7L).size());
        assertTrue(service.listByUser(7L).isEmpty());
        assertTrue(service.listByUser(7L).isEmpty());
        verify(mapper, times(2)).selectList(any());
    }
}
