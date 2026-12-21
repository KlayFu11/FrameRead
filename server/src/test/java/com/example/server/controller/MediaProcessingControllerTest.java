package com.example.server.controller;

import com.example.server.entity.MediaFile;
import com.example.server.service.AudioExportService;
import com.example.server.service.MediaService;
import com.example.server.service.TaskEventService;
import com.example.server.service.TranscriptionTaskService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MediaProcessingControllerTest {

    @TempDir
    Path tempDir;

    @Test
    void downloadEncodesSpacesWithPercent20InRfc5987ContentDisposition() throws Exception {
        AudioExportService audioExport = mock(AudioExportService.class);
        MediaService mediaService = mock(MediaService.class);
        MediaProcessingController controller = new MediaProcessingController(
                audioExport, mediaService, mock(TranscriptionTaskService.class), mock(TaskEventService.class));

        MediaFile mediaFile = new MediaFile();
        mediaFile.setId(7L);
        mediaFile.setFilename("测试 视频 01.mp4");
        Path exported = Files.write(tempDir.resolve("exported.mp3"), new byte[]{1, 2, 3});
        when(mediaService.requireOwnedMedia(7L, 3L)).thenReturn(mediaFile);
        when(audioExport.exportMp3(mediaFile)).thenReturn(exported);

        ResponseEntity<StreamingResponseBody> response = controller.download(7L, 3L);

        assertEquals(200, response.getStatusCode().value());
        assertEquals("audio/mpeg", response.getHeaders().getContentType().toString());
        String disposition = response.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION);
        assertNotNull(disposition);
        assertTrue(disposition.startsWith("attachment;"));
        int marker = disposition.indexOf("filename*=UTF-8''");
        assertTrue(marker >= 0, "Expected RFC 5987 filename* parameter: " + disposition);
        String encodedFilename = disposition.substring(marker + "filename*=UTF-8''".length());
        assertEquals("%E6%B5%8B%E8%AF%95%20%E8%A7%86%E9%A2%91%2001.mp3", encodedFilename);
        assertFalse(encodedFilename.contains("+"));

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertNotNull(response.getBody());
        response.getBody().writeTo(out);
        assertArrayEquals(new byte[]{1, 2, 3}, out.toByteArray());
        assertFalse(Files.exists(exported));
    }

    @Test
    void downloadEncodesQuotedFilenameAndPathSeparatorsInContentDisposition() throws Exception {
        var audioExport = mock(AudioExportService.class);
        var mediaService = mock(MediaService.class);
        var controller = new MediaProcessingController(
                audioExport, mediaService, mock(TranscriptionTaskService.class), mock(TaskEventService.class));
        var media = new MediaFile();
        media.setFilename("a\"b\\c;d/e\r\nf.mkv");
        when(mediaService.requireOwnedMedia(11L, 3L)).thenReturn(media);
        when(audioExport.exportMp3(media)).thenReturn(tempDir.resolve("export.mp3"));

        var headers = controller.download(11L, 3L).getHeaders();
        String disposition = headers.getFirst(HttpHeaders.CONTENT_DISPOSITION);
        assertNotNull(disposition);
        assertTrue(disposition.startsWith("attachment;"));
        assertFalse(disposition.contains("\r"));
        assertFalse(disposition.contains("\n"));
        assertTrue(disposition.endsWith("filename*=UTF-8''a%22b%5Cc%3Bd%2Fe%20f.mp3"), disposition);
        assertEquals("a\"b\\c;d/e f.mp3", headers.getContentDisposition().getFilename());
    }

    @Test
    void downloadFallsBackToAudioMp3WhenFilenameIsMissing() throws Exception {
        AudioExportService audioExport = mock(AudioExportService.class);
        MediaService mediaService = mock(MediaService.class);
        MediaProcessingController controller = new MediaProcessingController(
                audioExport, mediaService, mock(TranscriptionTaskService.class), mock(TaskEventService.class));

        MediaFile mediaFile = new MediaFile();
        mediaFile.setId(8L);
        Path exported = Files.write(tempDir.resolve("fallback.mp3"), new byte[]{9});
        when(mediaService.requireOwnedMedia(8L, 3L)).thenReturn(mediaFile);
        when(audioExport.exportMp3(mediaFile)).thenReturn(exported);

        ResponseEntity<StreamingResponseBody> response = controller.download(8L, 3L);
        String disposition = response.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION);
        assertNotNull(disposition);
        assertTrue(disposition.contains("filename*=UTF-8''audio.mp3"));
    }

    @Test
    void downloadSanitizesControlCharsAndDotOnlyFilenames() throws Exception {
        AudioExportService audioExport = mock(AudioExportService.class);
        MediaService mediaService = mock(MediaService.class);
        MediaProcessingController controller = new MediaProcessingController(
                audioExport, mediaService, mock(TranscriptionTaskService.class), mock(TaskEventService.class));

        MediaFile dotOnly = new MediaFile();
        dotOnly.setId(9L);
        dotOnly.setFilename(".mp4");
        Path exportedDot = Files.write(tempDir.resolve("dot.mp3"), new byte[]{1});
        when(mediaService.requireOwnedMedia(9L, 3L)).thenReturn(dotOnly);
        when(audioExport.exportMp3(dotOnly)).thenReturn(exportedDot);

        String dotDisposition = controller.download(9L, 3L).getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION);
        assertNotNull(dotDisposition);
        assertTrue(dotDisposition.contains("filename*=UTF-8''audio.mp3"));

        MediaFile controlChars = new MediaFile();
        controlChars.setId(10L);
        controlChars.setFilename("bad\r\nname.mp4");
        Path exportedCtrl = Files.write(tempDir.resolve("ctrl.mp3"), new byte[]{2});
        when(mediaService.requireOwnedMedia(10L, 3L)).thenReturn(controlChars);
        when(audioExport.exportMp3(controlChars)).thenReturn(exportedCtrl);

        String ctrlDisposition = controller.download(10L, 3L).getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION);
        assertNotNull(ctrlDisposition);
        assertFalse(ctrlDisposition.contains("\r"));
        assertFalse(ctrlDisposition.contains("\n"));
        assertTrue(ctrlDisposition.contains("filename*=UTF-8''bad%20name.mp3"));
    }
}
