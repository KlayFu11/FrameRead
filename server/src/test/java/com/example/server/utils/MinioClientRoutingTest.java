package com.example.server.utils;

import io.minio.GetObjectArgs;
import io.minio.GetObjectResponse;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class MinioClientRoutingTest {
    @TempDir Path directory;

    @Test
    void onlyEvidencePutsAndObjectDeletesUseTheBoundedClient() throws Exception {
        MinioClient video = mock(MinioClient.class);
        MinioClient bounded = mock(MinioClient.class);
        MinioUtils minio = new MinioUtils(video, bounded, "videos", "http://localhost:9000");
        minio.uploadFile(new MockMultipartFile("video", "sample.mp4", "video/mp4", new byte[] {1}));
        minio.uploadObject("merged.mp4", new ByteArrayInputStream(new byte[] {1}), 1, "video/mp4");
        when(video.getObject(any(GetObjectArgs.class))).thenReturn(mock(GetObjectResponse.class));
        minio.copyObjectTo("merged.mp4", new ByteArrayOutputStream());
        Path frame = Files.write(directory.resolve("frame.jpg"), new byte[] {1});
        minio.uploadLocalObject(frame.toFile(), "media/7/evidence-frames/frame.jpg");
        minio.removeObject("media/7/evidence-frames/frame.jpg");
        verify(video, times(2)).putObject(any(PutObjectArgs.class));
        verify(video).getObject(any(GetObjectArgs.class));
        verify(video, never()).removeObject(any(RemoveObjectArgs.class));
        verify(bounded).putObject(any(PutObjectArgs.class));
        verify(bounded).removeObject(any(RemoveObjectArgs.class));
        verify(bounded, never()).getObject(any(GetObjectArgs.class));
    }
}
