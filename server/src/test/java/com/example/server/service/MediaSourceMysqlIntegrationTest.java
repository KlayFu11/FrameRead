package com.example.server.service;

import com.example.server.controller.ApiExceptionHandler;
import com.example.server.controller.MediaController;
import com.example.server.dto.MediaSummary;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.AgentCheckpointMapper;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.service.source.SourceIdentity;
import com.example.server.utils.MinioUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringJUnitConfig(MediaLifecycleMysqlIntegrationTest.Config.class)
@EnabledIfEnvironmentVariable(named = "S3_MYSQL_INTEGRATION", matches = "true")
class MediaSourceMysqlIntegrationTest {
    @Autowired MediaFileMapper mapper;
    @Autowired MediaLifecycleService lifecycle;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    private final List<Long> fixtures = new ArrayList<>();
    private MediaService media;
    private MinioUtils objects;
    private MockMvc api;

    @BeforeEach void setup() {
        objects = mock(MinioUtils.class);
        media = new MediaService(mapper, mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS), objects,
                json, lifecycle, mock(MediaCleanupService.class), mock(AgentCheckpointMapper.class), mock(TaskEventService.class));
        api = MockMvcBuilders.standaloneSetup(new MediaController(mock(ChunkUploadService.class),
                mock(MediaIngestService.class), media, new MediaSourceService(media, json)))
                .setControllerAdvice(new ApiExceptionHandler()).build();
    }

    @AfterEach void removeOwnFixtures() {
        for (Long id : fixtures) jdbc.update("DELETE FROM media_files WHERE id=?", id);
    }

    @Test void sourceProjectionIsOwnedAndDoesNotExposeInternalPayloadOrChangeListShape() throws Exception {
        MediaFile row = fixture();
        row.setSourceType("YOUTUBE");
        row.setSourceSha256("a".repeat(64));
        row.setSourceIdentity(json.writeValueAsString(new SourceIdentity("YOUTUBE",
                "https://www.youtube.com/watch?v=abcdefghijk", "YouTube", "abcdefghijk", null, null,
                "selected title", 3.0, "https://www.youtube.com/watch?v=abcdefghijk", true)));
        mapper.updateById(row);
        api.perform(get("/media/source").param("id", row.getId().toString())
                        .requestAttr(AuthService.REQUEST_USER_ID, 9000034L))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.videoId").value("abcdefghijk"))
                .andExpect(jsonPath("$.data.adoptionState").value("UNFIXED"))
                .andExpect(jsonPath("$.data.sourceSha256").doesNotExist())
                .andExpect(jsonPath("$.data.filePath").doesNotExist());
        String publicList = json.writeValueAsString(MediaSummary.from(lifecycle.requireOwned(row.getId(), 9000034L)));
        assertFalse(publicList.contains("sourceIdentity"));
        assertFalse(publicList.contains("sourceSha256"));
        api.perform(get("/media/source").param("id", row.getId().toString())
                        .requestAttr(AuthService.REQUEST_USER_ID, 9000035L)).andExpect(status().isForbidden());
        lifecycle.markDeleted(row.getId(), 9000034L, List.of(), () -> {});
        api.perform(get("/media/source").param("id", row.getId().toString())
                        .requestAttr(AuthService.REQUEST_USER_ID, 9000034L)).andExpect(status().isNotFound());
        assertNull(mapper.selectTombstone(row.getId()).getSourceIdentity());
        assertNull(mapper.selectTombstone(row.getId()).getSourceSha256());
    }

    @Test void legacySourceRemainsUnknownInsteadOfInferringFromFilename() throws Exception {
        MediaFile row = fixture();
        api.perform(get("/media/source").param("id", row.getId().toString())
                        .requestAttr(AuthService.REQUEST_USER_ID, 9000034L))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.sourceType").value("LEGACY_UNKNOWN"))
                .andExpect(jsonPath("$.data.adoptionState").value("LEGACY_UNKNOWN"))
                .andExpect(jsonPath("$.data.videoId").isEmpty());
    }

    @Test void multipartUploadPersistsActualByteSha256AndLocalIdentity() throws Exception {
        when(objects.uploadFile(any())).thenReturn("http://fixture/media/local.mp4");
        var ingest = new MediaIngestService(objects, mock(UrlImportService.class), media);
        MediaFile saved = ingest.ingestFile(new MockMultipartFile("file", "local.mp4", "video/mp4",
                "abc".getBytes(StandardCharsets.UTF_8)), 9000034L);
        fixtures.add(saved.getId());
        MediaFile actual = lifecycle.requireOwned(saved.getId(), 9000034L);
        assertEquals("LOCAL", actual.getSourceType());
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", actual.getSourceSha256());
        assertEquals("900150983cd24fb0d6963f7d28e17f72", actual.getContentHash());
    }

    private MediaFile fixture() {
        MediaFile row = new MediaFile();
        row.setUserId(9000034L); row.setFilename("youtube-abcdefghijk.mp4"); row.setStatus("COMPLETED");
        row.setUploadTime(java.time.LocalDateTime.now()); row.setFilePath("http://fixture/media/legacy.mp4");
        assertEquals(1, mapper.insert(row)); fixtures.add(row.getId()); return row;
    }
}
