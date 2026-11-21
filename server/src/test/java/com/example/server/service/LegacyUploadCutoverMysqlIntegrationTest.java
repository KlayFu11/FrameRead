package com.example.server.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.PlatformTransactionManager;

import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringJUnitConfig(MediaLifecycleMysqlIntegrationTest.Config.class)
@EnabledIfEnvironmentVariable(named = "S2_MYSQL_INTEGRATION", matches = "true")
class LegacyUploadCutoverMysqlIntegrationTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ObjectMapper json;
    private final List<String> ids = new ArrayList<>();
    private final List<Long> mediaIds = new ArrayList<>();
    private UploadObjectStore objects;
    private LegacyUploadCutover cutover;

    @BeforeEach void setup() {
        objects = mock(UploadObjectStore.class);
        cutover = new LegacyUploadCutover(jdbc, transactions, json, objects);
    }

    @AfterEach void cleanupOwnFixtures() {
        ids.forEach(id -> jdbc.update("DELETE FROM upload_sessions WHERE upload_id=?", id));
        mediaIds.forEach(id -> jdbc.update("DELETE FROM media_files WHERE id=?", id));
    }

    @Test void receiptBackfillsTombstoneWithoutResurrectionAndReplaysIdempotently() {
        long media = media(true);
        var snapshot = snapshot(media, Set.of(), 9000041L);
        assertEquals("VERIFIED_COMPLETED", cutover.completed(snapshot, false));
        assertNull(jdbc.queryForObject("SELECT upload_id FROM media_files WHERE id=?", String.class, media));
        assertEquals("BOUND", cutover.completed(snapshot, true));
        assertEquals("ALREADY_BOUND", cutover.completed(snapshot, true));
        assertEquals(1, jdbc.queryForObject("SELECT deleted FROM media_files WHERE id=?", Integer.class, media));
        assertEquals(snapshot.uploadId(), jdbc.queryForObject("SELECT upload_id FROM media_files WHERE id=?", String.class, media));
        verifyNoInteractions(objects);
    }

    @Test void rejectsWrongOwnerAndConflictingUploadReceipt() {
        long media = media(false);
        assertThrows(IllegalArgumentException.class, () -> cutover.completed(snapshot(media, Set.of(), 9000042L), true));
        var first = snapshot(media, Set.of(), 9000041L);
        cutover.completed(first, true);
        assertThrows(IllegalArgumentException.class, () -> cutover.completed(snapshot(media, Set.of(), 9000041L), true));
        assertEquals(first.uploadId(), jdbc.queryForObject("SELECT upload_id FROM media_files WHERE id=?", String.class, media));
    }

    @Test void importsOnlyVerifiedPartsAtomicallyAndNeverOverwritesAnExistingLedger() throws Exception {
        byte[] bytes = new byte[]{1, 4, 9};
        doAnswer(call -> { call.getArgument(1, OutputStream.class).write(bytes); return null; }).when(objects).copyTo(anyString(), any());
        var snapshot = snapshot(null, Set.of(0), 9000041L);
        assertThrows(IllegalArgumentException.class, () -> cutover.unfinished(snapshot, false));
        assertEquals("IMPORTED", cutover.unfinished(snapshot, true));
        String stored = jdbc.queryForObject("SELECT ledger FROM upload_sessions WHERE upload_id=?", String.class, snapshot.uploadId());
        UploadLedger ledger = json.readValue(stored, UploadLedger.class);
        assertEquals(3, ledger.getParts().get(0).length());
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)), ledger.getParts().get(0).sha256());
        assertEquals("SETTLED", ledger.getOperations().get("legacy-part-0").getWriteState());
        assertFalse(ledger.getOperations().get("legacy-part-0").isAdopted());
        assertEquals("ALREADY_DURABLE", cutover.unfinished(snapshot, true));
        assertEquals(stored, jdbc.queryForObject("SELECT ledger FROM upload_sessions WHERE upload_id=?", String.class, snapshot.uploadId()));
        verify(objects, times(1)).copyTo(anyString(), any());
        verify(objects, never()).put(anyString(), any(), anyLong(), anyBoolean());
        verify(objects, never()).remove(anyString());
    }

    @Test void interruptedVerificationLeavesNoPartialSessionAndCanRetry() throws Exception {
        var snapshot = snapshot(null, Set.of(0, 1), 9000041L);
        doAnswer(call -> {
            if (call.getArgument(0, String.class).endsWith("part-1")) throw new java.io.IOException("fixture missing part");
            call.getArgument(1, OutputStream.class).write(1); return null;
        }).when(objects).copyTo(anyString(), any());
        assertThrows(java.io.IOException.class, () -> cutover.unfinished(snapshot, true));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM upload_sessions WHERE upload_id=?", Integer.class, snapshot.uploadId()));
        doAnswer(call -> { call.getArgument(1, OutputStream.class).write(1); return null; }).when(objects).copyTo(anyString(), any());
        assertEquals("IMPORTED", cutover.unfinished(snapshot, true));
        UploadLedger ledger = json.readValue(jdbc.queryForObject("SELECT ledger FROM upload_sessions WHERE upload_id=?", String.class, snapshot.uploadId()), UploadLedger.class);
        assertEquals(Set.of(0, 1), ledger.getParts().keySet());
    }

    @Test void oversizedPartIsRejectedWithoutPublishingSession() throws Exception {
        doAnswer(call -> { call.getArgument(1, OutputStream.class).write(new byte[5 * 1024 * 1024 + 1]); return null; }).when(objects).copyTo(anyString(), any());
        var snapshot = snapshot(null, Set.of(0), 9000041L);
        assertThrows(java.io.IOException.class, () -> cutover.unfinished(snapshot, true));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM upload_sessions WHERE upload_id=?", Integer.class, snapshot.uploadId()));
    }

    @Test void sameUploadCannotBindTwoDifferentMediaEvenWithMatchingNames() {
        long firstMedia = media(false), secondMedia = media(false);
        var first = snapshot(firstMedia, Set.of(), 9000041L);
        cutover.completed(first, true);
        var conflicting = new LegacyUploadCutover.Snapshot(first.uploadId(), first.userId(), first.filename(),
                first.totalChunks(), secondMedia, Set.of(), first.expiresAt());
        assertThrows(IllegalArgumentException.class, () -> cutover.completed(conflicting, true));
        assertNull(jdbc.queryForObject("SELECT upload_id FROM media_files WHERE id=?", String.class, secondMedia));
    }

    @Test void expiredUnfinishedMetadataCannotCreateAReplacementSession() {
        var current = snapshot(null, Set.of(), 9000041L);
        var expired = new LegacyUploadCutover.Snapshot(current.uploadId(), current.userId(), current.filename(),
                current.totalChunks(), null, Set.of(), System.currentTimeMillis() - 1);
        assertThrows(IllegalArgumentException.class, () -> cutover.unfinished(expired, true));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM upload_sessions WHERE upload_id=?", Integer.class, current.uploadId()));
        verifyNoInteractions(objects);
    }

    private LegacyUploadCutover.Snapshot snapshot(Long media, Set<Integer> parts, long owner) {
        String id = UUID.randomUUID().toString(); ids.add(id);
        return new LegacyUploadCutover.Snapshot(id, owner, "legacy-fixture.mp4", 2, media, parts, System.currentTimeMillis() + 60_000);
    }

    private long media(boolean deleted) {
        String path = "test://legacy-cutover/" + UUID.randomUUID();
        jdbc.update("INSERT INTO media_files(user_id,filename,file_path,status,upload_time,deleted) VALUES(9000041,'legacy-fixture.mp4',?,'COMPLETED',CURRENT_TIMESTAMP,?)", path, deleted ? 1 : 0);
        long id = jdbc.queryForObject("SELECT id FROM media_files WHERE file_path=?", Long.class, path);
        mediaIds.add(id); return id;
    }
}
