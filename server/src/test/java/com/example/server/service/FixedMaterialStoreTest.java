package com.example.server.service;

import com.example.server.dto.AnalysisMode;
import com.example.server.dto.FixedMediaMaterials;
import com.example.server.dto.VideoContext;
import com.example.server.exception.BusinessException;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.AgentCheckpointMapper;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.service.mode.ModeRegistry;
import com.example.server.utils.MinioUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.nio.file.Files;
import java.io.OutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FixedMaterialStoreTest {
    final MediaFileMapper media = mock(MediaFileMapper.class);
    final AgentCheckpointMapper checkpoints = mock(AgentCheckpointMapper.class);
    final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
    final ObjectMapper json = new ObjectMapper();
    final MinioUtils objects = mock(MinioUtils.class);
    final MediaFile row = new MediaFile();
    final Map<String, String> records = new HashMap<>();
    final Map<String, byte[]> objectData = new HashMap<>();
    final MediaLifecycleService lifecycle = new MediaLifecycleService(media, manager, json);
    final Clock clock = Clock.fixed(Instant.parse("2026-11-23T00:00:00Z"), ZoneOffset.UTC);

    FixedMaterialStoreTest() {
        row.setId(42L);
        when(media.lockById(42L)).thenReturn(row);
        when(media.selectById(42L)).thenReturn(row);
        when(media.saveLifecycle(any(), anyLong())).thenReturn(1);
        when(checkpoints.findPayload(eq(42L), anyString())).thenAnswer(c -> records.get(c.getArgument(1)));
        doAnswer(c -> { records.put(c.getArgument(1), c.getArgument(3)); return null; })
                .when(checkpoints).upsert(eq(42L), anyString(), anyString(), anyString());
        doAnswer(c -> { records.put(c.getArgument(1), c.getArgument(3)); return null; })
                .when(checkpoints).upsertDue(eq(42L), anyString(), anyString(), anyString(), any());
        when(media.adoptMaterials(eq(42L), anyString(), anyString(), anyString())).thenAnswer(c -> {
            row.setFixedMaterialsAttemptId(c.getArgument(1));
            row.setFixedMaterialsFingerprint(c.getArgument(2));
            row.setFixedMaterialsAdoption(c.getArgument(3));
            return 1;
        });
        when(objects.objectUrl(anyString())).thenAnswer(c -> "http://objects/bucket/" + c.getArgument(0));
        when(objects.isEvidenceFrame(anyString())).thenAnswer(c -> {
            String url = c.getArgument(0);
            return url != null && url.startsWith("http://objects/bucket/media/42/evidence-frames/");
        });
        when(objects.isManagedFile(anyString(), anyString())).thenAnswer(c -> {
            String url = c.getArgument(0);
            String prefix = c.getArgument(1);
            return url != null && url.startsWith("http://objects/bucket/" + prefix + "/");
        });
        try {
            when(objects.uploadLocalObject(any(), anyString())).thenAnswer(c -> {
                objectData.put(c.getArgument(1), Files.readAllBytes(((java.io.File)c.getArgument(0)).toPath()));
                return objects.objectUrl(c.getArgument(1));
            });
            doAnswer(c -> {
                byte[] bytes = objectData.get(c.getArgument(0));
                if (bytes == null) throw new IllegalStateException("NoSuchKey");
                ((OutputStream)c.getArgument(1)).write(bytes);
                return null;
            }).when(objects).copyObjectTo(anyString(), any());
            doAnswer(c -> {
                String url = c.getArgument(0);
                String key = url.substring(url.indexOf("/bucket/") + "/bucket/".length());
                byte[] bytes = objectData.get(key);
                if (bytes == null) throw new IllegalStateException("NoSuchKey");
                ((OutputStream)c.getArgument(1)).write(bytes);
                return null;
            }).when(objects).copyManagedFileTo(anyString(), any());
        } catch (Exception error) { throw new IllegalStateException(error); }
    }

    FixedMaterialStore store(Clock time) {
        return new FixedMaterialStore(media, checkpoints, lifecycle, objects, json, manager, time);
    }

    @Test
    void anUnadmittedMessageCannotCreateExecutionAuthorization() {
        assertThrows(FixedMaterialStore.AuthorizationRejectedException.class,
                () -> store(clock).claimExecution(42L, "goal", AnalysisMode.GENERAL, "forged"));
        assertTrue(records.isEmpty());
    }

    @Test
    void duplicateExecutionIsBusyAndExpiredExecutionCannotRenewOrFinish() {
        FixedMaterialStore store = store(clock);
        String admission = store.admit(42L, "goal", AnalysisMode.GENERAL);
        assertEquals(admission, store.admit(42L, "goal", AnalysisMode.GENERAL));
        var first = store.claimExecution(42L, "goal", AnalysisMode.GENERAL, admission);
        assertThrows(FixedMaterialStore.MaterialCoordinationException.class,
                () -> store.claimExecution(42L, "goal", AnalysisMode.GENERAL, admission));
        FixedMaterialStore restarted = store(Clock.offset(clock, java.time.Duration.ofSeconds(121)));
        var replacement = restarted.claimExecution(42L, "goal", AnalysisMode.GENERAL, admission);
        assertNotEquals(first.executionId(), replacement.executionId());
        assertThrows(FixedMaterialStore.MaterialCoordinationException.class, () -> restarted.renewExecution(first));
        assertThrows(FixedMaterialStore.MaterialCoordinationException.class, () -> restarted.finishExecution(first));
        restarted.finishExecution(replacement);
        assertNull(restarted.claimExecution(42L, "goal", AnalysisMode.GENERAL, admission));
    }

    @Test
    void buildIsMediaScopedAndAnExpiredBuilderCannotPublish() {
        FixedMaterialStore store = store(clock);
        String one = store.admit(42L, "one", AnalysisMode.GENERAL);
        String two = store.admit(42L, "two", AnalysisMode.REVIEW);
        var first = store.claimBuild(store.claimExecution(42L, "one", AnalysisMode.GENERAL, one));
        var second = store.claimExecution(42L, "two", AnalysisMode.REVIEW, two);
        assertThrows(FixedMaterialStore.MaterialCoordinationException.class, () -> store.claimBuild(second));
        FixedMaterialStore later = store(Clock.offset(clock, java.time.Duration.ofSeconds(121)));
        var replacement = later.claimBuild(later.claimExecution(42L, "two", AnalysisMode.REVIEW, two));
        assertNotEquals(first.attemptId(), replacement.attemptId());
        assertThrows(FixedMaterialStore.MaterialCoordinationException.class, () -> later.renewBuild(first));
    }

    FixedMediaMaterials material() {
        var text = new FixedMediaMaterials.TextMaterial("ASR", "zh", null, "SEGMENT", "text",
                " raw text ".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                List.of(new FixedMediaMaterials.TextObservation(0, 1300, " raw text ", "saved text", "SEGMENT", "VALID")), List.of());
        var context = FixedMaterialContext.compose("media:42", text, List.of());
        var unsigned = new FixedMediaMaterials("1", null, "1", "1", text, List.of(), context);
        return new FixedMediaMaterials("1", FixedMaterialFingerprint.calculate(unsigned), "1", "1", text, List.of(), context);
    }

    FixedMediaMaterials materialWithFrame(String key, byte[] bytes) {
        String url = objects.objectUrl(key);
        var frame = new FixedMediaMaterials.FrameMaterial(1300, FixedMaterialFingerprint.sha256(bytes),
                "", "EMPTY", url, "AVAILABLE");
        var text = new FixedMediaMaterials.TextMaterial("ASR", "zh", null, "SEGMENT", "text",
                " raw text ".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                List.of(new FixedMediaMaterials.TextObservation(0, 1300, " raw text ", "saved text", "SEGMENT", "VALID")), List.of());
        var context = FixedMaterialContext.compose("media:42", text, List.of(frame));
        var unsigned = new FixedMediaMaterials("1", null, "1", "1", text, List.of(frame), context);
        return new FixedMediaMaterials("1", FixedMaterialFingerprint.calculate(unsigned), "1", "1", text,
                List.of(frame), context);
    }

    FixedMaterialStore.BuildClaim claim(FixedMaterialStore store) {
        return store.claimBuild(store.claimExecution(42L, "goal", AnalysisMode.GENERAL,
                store.admit(42L, "goal", AnalysisMode.GENERAL)));
    }

    @Test
    void publishedSnapshotSurvivesRestartAndMissingPayloadNeverBecomesABuildMiss() {
        FixedMaterialStore first = store(clock);
        var claim = claim(first);
        var candidate = material();
        first.publish(claim, candidate);
        FixedMediaMaterials restored = store(clock).read(42L);
        assertEquals(candidate.context(), restored.context());
        assertEquals(candidate.fingerprint(), restored.fingerprint());
        assertArrayEquals(candidate.text().original(), restored.text().original());
        first.abandon(claim);
        assertTrue(lifecycle.manifest(row).items.stream().allMatch(i -> "ADOPTED".equals(i.candidateState)));
        objectData.clear();
        BusinessException missing = assertThrows(BusinessException.class, () -> store(clock).read(42L));
        assertEquals("SOURCE_MATERIALS_UNAVAILABLE", missing.getMessage());
        assertEquals(409, missing.errorCode().httpStatus().value());
        assertEquals("MATERIAL_SNAPSHOT_READ_FAILED", missing.getCause().getMessage());
        assertThrows(FixedMaterialStore.MaterialCoordinationException.class, () -> first.claimBuild(claim.execution()));
    }

    @Test
    void missingOrTamperedAvailableFrameFailsClosed() {
        FixedMaterialStore store = store(clock);
        var claim = claim(store);
        String key = "media/42/evidence-frames/frame-" + java.util.UUID.randomUUID() + ".jpg";
        byte[] original = new byte[]{7, 8, 9};
        objectData.put(key, original);
        String token = lifecycle.reserveCandidate(42L, claim.attemptId(),
                new com.example.server.dto.MediaCleanupResource("OBJECT", objects.objectUrl(key)),
                java.time.Duration.ofSeconds(120));
        lifecycle.settleCandidate(42L, token, true);
        store.publish(claim, materialWithFrame(key, original));

        objectData.remove(key);
        BusinessException missing = assertThrows(BusinessException.class, () -> store.read(42L));
        assertEquals("MATERIAL_FRAME_READ_FAILED", missing.getCause().getMessage());
        objectData.put(key, new byte[]{1, 2, 3});
        BusinessException tampered = assertThrows(BusinessException.class, () -> store.read(42L));
        assertEquals("MATERIAL_FRAME_DIGEST_MISMATCH", tampered.getCause().getMessage());
    }

    @Test
    void corruptedManifestAndTamperedPayloadFailClosed() {
        FixedMaterialStore store = store(clock);
        store.publish(claim(store), material());
        objectData.replaceAll((key, value) -> "{}".getBytes());
        BusinessException tamperedPayload = assertThrows(BusinessException.class, () -> store.read(42L));
        assertEquals("MATERIAL_PAYLOAD_DIGEST_MISMATCH", tamperedPayload.getCause().getMessage());
        records.put("media:fixed-materials", "{");
        BusinessException corruptedManifest = assertThrows(BusinessException.class, () -> store.read(42L));
        assertEquals("MATERIAL_MANIFEST_READ_FAILED", corruptedManifest.getCause().getMessage());
    }

    @Test
    void validPayloadWithChangedContentFailsFingerprintCheck() throws Exception {
        FixedMaterialStore store = store(clock);
        store.publish(claim(store), material());
        String objectKey = objectData.keySet().stream().findFirst().orElseThrow();
        ObjectNode payload = (ObjectNode) json.readTree(objectData.get(objectKey));
        ObjectNode observation = (ObjectNode) payload.path("text").path("observations").get(0);
        observation.put("normalizedText", "tampered");
        byte[] tampered = json.writeValueAsBytes(payload);
        objectData.put(objectKey, tampered);
        ObjectNode manifest = (ObjectNode) json.readTree(records.get("media:fixed-materials"));
        manifest.put("payloadSha256", FixedMaterialFingerprint.sha256(tampered));
        records.put("media:fixed-materials", json.writeValueAsString(manifest));

        BusinessException failure = assertThrows(BusinessException.class, () -> store.read(42L));
        assertEquals("MATERIAL_PAYLOAD_FINGERPRINT_MISMATCH", failure.getCause().getMessage());
    }

    @Test
    void forgedOrCrossMediaFrameReferenceCannotBePublished() throws Exception {
        FixedMaterialStore store = store(clock);
        var claim = claim(store);
        BusinessException forged = assertThrows(BusinessException.class,
                () -> store.publish(claim, materialWithFrameReference(
                        "http://attacker.invalid/bucket/media/42/evidence-frames/fake.jpg")));
        assertEquals(409, forged.errorCode().httpStatus().value());
        assertEquals("MATERIAL_FRAME_OWNERSHIP_MISMATCH", forged.getCause().getMessage());
        BusinessException crossMedia = assertThrows(BusinessException.class,
                () -> store.publish(claim, materialWithFrameReference(
                        "http://objects/bucket/media/99/evidence-frames/foreign.jpg")));
        assertEquals(409, crossMedia.errorCode().httpStatus().value());
        assertEquals("MATERIAL_FRAME_OWNERSHIP_MISMATCH", crossMedia.getCause().getMessage());
        verify(objects, never()).uploadLocalObject(any(), anyString());
    }

    @Test
    void validContextReadsThenTamperedContextFailsClosed() throws Exception {
        FixedMaterialStore store = store(clock);
        var claim = claim(store);
        String key = "media/42/evidence-frames/frame-" + java.util.UUID.randomUUID() + ".jpg";
        byte[] frameBytes = new byte[]{7, 8, 9};
        objectData.put(key, frameBytes);
        String token = lifecycle.reserveCandidate(42L, claim.attemptId(),
                new com.example.server.dto.MediaCleanupResource("OBJECT", objects.objectUrl(key)),
                java.time.Duration.ofSeconds(120));
        lifecycle.settleCandidate(42L, token, true);
        FixedMediaMaterials candidate = materialWithFrame(key, frameBytes);
        store.publish(claim, candidate);
        assertEquals(candidate.context(), store.read(42L).context());

        String objectKey = objectData.keySet().stream()
                .filter(item -> item.contains("/materials/"))
                .findFirst().orElseThrow();
        ObjectNode payload = (ObjectNode) json.readTree(objectData.get(objectKey));
        ((ObjectNode) payload.path("context")).withArray("segments").removeAll();
        byte[] tampered = json.writeValueAsBytes(payload);
        objectData.put(objectKey, tampered);
        ObjectNode manifest = (ObjectNode) json.readTree(records.get("media:fixed-materials"));
        manifest.put("payloadSha256", FixedMaterialFingerprint.sha256(tampered));
        records.put("media:fixed-materials", json.writeValueAsString(manifest));

        BusinessException failure = assertThrows(BusinessException.class, () -> store.read(42L));
        assertEquals("MATERIAL_CONTEXT_MISMATCH", failure.getCause().getMessage());
    }

    private FixedMediaMaterials materialWithFrameReference(String url) {
        byte[] bytes = new byte[]{1, 2, 3};
        var frame = new FixedMediaMaterials.FrameMaterial(1300, FixedMaterialFingerprint.sha256(bytes),
                "", "EMPTY", url, "AVAILABLE");
        var text = new FixedMediaMaterials.TextMaterial("ASR", "zh", null, "SEGMENT", "text",
                " raw text ".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                List.of(new FixedMediaMaterials.TextObservation(0, 1300, " raw text ", "saved text", "SEGMENT", "VALID")), List.of());
        var context = FixedMaterialContext.compose("media:42", text, List.of(frame));
        var unsigned = new FixedMediaMaterials("1", null, "1", "1", text, List.of(frame), context);
        return new FixedMediaMaterials("1", FixedMaterialFingerprint.calculate(unsigned), "1", "1", text,
                List.of(frame), context);
    }

    @Test
    void expiredOrDeletedBuilderCannotPutOrPublish() throws Exception {
        FixedMaterialStore store = store(clock);
        var claim = claim(store);
        var later = store(Clock.offset(clock, java.time.Duration.ofSeconds(121)));
        assertThrows(FixedMaterialStore.MaterialCoordinationException.class, () -> later.publish(claim, material()));
        row.setDeleted(true);
        assertThrows(FixedMaterialStore.MaterialCoordinationException.class, () -> store.publish(claim, material()));
        verify(objects, never()).uploadLocalObject(any(), anyString());
    }

    @Test
    void unknownPutRemainsUnsettledAndIsNotDeletedAfterAbandonment() throws Exception {
        var store = store(clock);
        var claim = claim(store);
        doThrow(new java.io.IOException("timeout")).when(objects).uploadLocalObject(any(), anyString());
        assertThrows(FixedMaterialStore.MaterialCoordinationException.class, () -> store.publish(claim, material()));
        store.abandon(claim);
        var item = lifecycle.manifest(row).items.getFirst();
        assertFalse(item.settled);
        assertEquals("ABANDONED", item.candidateState);
        assertFalse(item.done);
    }

    @Test
    void commitAcknowledgementLostReturnsTheDurableSnapshot() {
        var store = store(clock);
        var claim = claim(store);
        var failedOnce = new java.util.concurrent.atomic.AtomicBoolean();
        doAnswer(c -> {
            if (row.getFixedMaterialsFingerprint() != null && failedOnce.compareAndSet(false, true))
                throw new IllegalStateException("commit acknowledgement lost");
            return null;
        }).when(manager).commit(any());
        assertEquals(material().fingerprint(), store.publish(claim, material()).fingerprint());
        assertTrue(failedOnce.get());
        assertEquals("ADOPTED", lifecycle.manifest(row).items.getFirst().candidateState);
    }

    @Test
    void readbackUnavailableAfterCommitKeepsCandidateResources() {
        var store = store(clock);
        var claim = claim(store);
        doAnswer(c -> {
            if (row.getFixedMaterialsFingerprint() != null) {
                when(media.lockById(42L)).thenThrow(new IllegalStateException("database unavailable"));
                throw new IllegalStateException("commit acknowledgement lost");
            }
            return null;
        }).when(manager).commit(any());
        var error = assertThrows(FixedMaterialStore.MaterialCoordinationException.class, () -> store.publish(claim, material()));
        assertEquals("MATERIAL_COMMIT_UNKNOWN", error.getMessage());
        assertFalse(objectData.isEmpty());
        verify(objects, never()).removeFile(any());
    }

    @Test
    void failedUnreferencedFrameDoesNotBlockPublishingUsableText() {
        var store = store(clock);
        var claim = claim(store);
        String frame = lifecycle.reserveCandidate(42L, claim.attemptId(),
                new com.example.server.dto.MediaCleanupResource("OBJECT", "failed-frame"), java.time.Duration.ofSeconds(120));
        lifecycle.settleCandidate(42L, frame, false);
        store.publish(claim, material());
        var items = lifecycle.manifest(row).items;
        assertEquals("ABANDONED", items.getFirst().candidateState);
        assertFalse(items.getFirst().settled);
        assertEquals("ADOPTED", items.getLast().candidateState);
        assertEquals(material().context(), store.read(42L).context());
    }

    @Test
    void recoveryWindowCannotBeExtendedByRenewalOrAnOldAdmission() {
        var first = store(clock);
        String admission = first.admit(42L, "goal", AnalysisMode.GENERAL);
        var execution = first.claimExecution(42L, "goal", AnalysisMode.GENERAL, admission);
        var nearEnd = store(Clock.offset(clock, java.time.Duration.ofHours(6).minusSeconds(60)));
        var last = nearEnd.claimExecution(42L, "goal", AnalysisMode.GENERAL, admission);
        assertEquals(execution.deadlineMs(), last.deadlineMs());
        nearEnd.renewExecution(last);
        var expired = store(Clock.offset(clock, java.time.Duration.ofHours(6)));
        assertThrows(FixedMaterialStore.MaterialCoordinationException.class, () -> expired.renewExecution(last));
        assertThrows(FixedMaterialStore.MaterialCoordinationException.class,
                () -> expired.claimExecution(42L, "goal", AnalysisMode.GENERAL, admission));
        assertNotEquals(admission, expired.admit(42L, "goal", AnalysisMode.GENERAL));
    }

    @Test
    void publishedMaterialsRegisterTheMediaAsAReuseCandidate() {
        var store = store(clock);
        var claim = claim(store);
        row.setUserId(1L);
        var reuse = mock(ReuseCandidateService.class);
        store.setReuseCandidateService(reuse);
        String sha = "a".repeat(64);
        var text = new FixedMediaMaterials.TextMaterial("ASR", null, null, "FRAGMENT", null, null,
                List.of(new FixedMediaMaterials.TextObservation(0, 1000, "raw", "raw", "FRAGMENT", "VALID")), List.of());
        var context = FixedMaterialContext.compose("media:42", text, List.of());
        var unsigned = new FixedMediaMaterials("s4-v2", null, "text-v1", "context-v1", text, List.of(), context,
                new FixedMediaMaterials.InputIdentity(sha, "YOUTUBE", "video", 1, "member"));
        var candidate = new FixedMediaMaterials("s4-v2", FixedMaterialFingerprint.calculate(unsigned),
                "text-v1", "context-v1", text, List.of(), context, unsigned.inputIdentity());

        store.publish(claim, candidate);

        verify(reuse).registerMaterial(1L, sha, 42L);
    }

    @Test
    void reusedFramesAreCopiedIntoTheTargetPrefixWithVerifiedDigests() {
        var store = store(clock);
        var claim = claim(store);
        byte[] bytes = {1, 2, 3};
        String sourceKey = "media/20/evidence-frames/source.jpg";
        String sourceUrl = objects.objectUrl(sourceKey);
        objectData.put(sourceKey, bytes);
        var sourceFrame = new FixedMediaMaterials.FrameMaterial(1300, FixedMaterialFingerprint.sha256(bytes),
                "", "EMPTY", sourceUrl, "AVAILABLE");
        var source = new FixedMediaMaterials("s4-v2", "f".repeat(64), "text-v1", "context-v1", null,
                List.of(sourceFrame), new VideoContext("source", "", List.of()),
                new FixedMediaMaterials.InputIdentity("a".repeat(64), "YOUTUBE", "video", 1, "member"));
        doAnswer(call -> {
            objectData.put(call.getArgument(1), bytes);
            return null;
        }).when(objects).copyObject(eq(sourceUrl), anyString());

        var copied = store.copyFrames(claim, source);

        assertEquals(1, copied.size());
        assertTrue(copied.getFirst().objectUrl().contains("/media/42/evidence-frames/"));
        assertEquals(sourceFrame.sha256(), copied.getFirst().sha256());
        assertEquals("AVAILABLE", copied.getFirst().objectStatus());
    }

    @Test
    void sourceDisappearingDuringCopyAbandonsTheReuseCandidate() {
        var store = store(clock);
        var claim = claim(store);
        byte[] bytes = {4, 5, 6};
        String sourceKey = "media/20/evidence-frames/source.jpg";
        String sourceUrl = objects.objectUrl(sourceKey);
        objectData.put(sourceKey, bytes);
        var sourceFrame = new FixedMediaMaterials.FrameMaterial(1300, FixedMaterialFingerprint.sha256(bytes),
                "", "EMPTY", sourceUrl, "AVAILABLE");
        var source = new FixedMediaMaterials("s4-v2", "f".repeat(64), "text-v1", "context-v1", null,
                List.of(sourceFrame), new VideoContext("source", "", List.of()),
                new FixedMediaMaterials.InputIdentity("a".repeat(64), "YOUTUBE", "video", 1, "member"));
        doThrow(new IllegalStateException("NoSuchKey")).when(objects).copyObject(eq(sourceUrl), anyString());

        assertThrows(FixedMaterialStore.ReuseSourceUnavailableException.class,
                () -> store.copyFrames(claim, source));
        assertTrue(lifecycle.manifest(row).items.stream()
                .allMatch(item -> "CANDIDATE".equals(item.candidateState) && item.settled));
    }

    @Test
    void targetWriteFailureKeepsCleanupObligationAndDoesNotFallbackAsSourceGone() {
        var store = store(clock);
        var claim = claim(store);
        byte[] bytes = {4, 5, 6};
        String sourceUrl = objects.objectUrl("media/20/evidence-frames/source.jpg");
        var sourceFrame = new FixedMediaMaterials.FrameMaterial(1300, FixedMaterialFingerprint.sha256(bytes),
                "", "EMPTY", sourceUrl, "AVAILABLE");
        var source = new FixedMediaMaterials("s4-v2", "f".repeat(64), "text-v1", "context-v1", null,
                List.of(sourceFrame), new VideoContext("source", "", List.of()),
                new FixedMediaMaterials.InputIdentity("a".repeat(64), "YOUTUBE", "video", 1, "member"));
        doThrow(new IllegalStateException("MinIO timeout")).when(objects).copyObject(eq(sourceUrl), anyString());

        assertThrows(FixedMaterialStore.ReuseTargetWriteUnknownException.class,
                () -> store.copyFrames(claim, source));
        assertTrue(lifecycle.manifest(row).items.stream()
                .allMatch(item -> "CANDIDATE".equals(item.candidateState) && !item.settled));
    }

    @Test
    void digestMismatchSettlesKnownTargetAndFallsBackAsMaterialMismatch() {
        var store = store(clock);
        var claim = claim(store);
        byte[] bytes = {7, 8, 9};
        String sourceUrl = objects.objectUrl("media/20/evidence-frames/source.jpg");
        var sourceFrame = new FixedMediaMaterials.FrameMaterial(1300, "c".repeat(64),
                "", "EMPTY", sourceUrl, "AVAILABLE");
        var source = new FixedMediaMaterials("s4-v2", "f".repeat(64), "text-v1", "context-v1", null,
                List.of(sourceFrame), new VideoContext("source", "", List.of()),
                new FixedMediaMaterials.InputIdentity("a".repeat(64), "YOUTUBE", "video", 1, "member"));
        doAnswer(call -> {
            objectData.put(call.getArgument(1), bytes);
            return null;
        }).when(objects).copyObject(eq(sourceUrl), anyString());

        assertThrows(FixedMaterialStore.ReuseMaterialMismatchException.class,
                () -> store.copyFrames(claim, source));
        assertTrue(lifecycle.manifest(row).items.stream()
                .allMatch(item -> "CANDIDATE".equals(item.candidateState) && item.settled));
    }

    @Test
    void copiedTargetReadFailureKeepsKnownWriteSettledAndFallsBackAsMaterialMismatch() {
        var store = store(clock);
        var claim = claim(store);
        byte[] bytes = {7, 8, 9};
        String sourceUrl = objects.objectUrl("media/20/evidence-frames/source.jpg");
        var sourceFrame = new FixedMediaMaterials.FrameMaterial(1300, FixedMaterialFingerprint.sha256(bytes),
                "", "EMPTY", sourceUrl, "AVAILABLE");
        var source = new FixedMediaMaterials("s4-v2", "f".repeat(64), "text-v1", "context-v1", null,
                List.of(sourceFrame), new VideoContext("source", "", List.of()),
                new FixedMediaMaterials.InputIdentity("a".repeat(64), "YOUTUBE", "video", 1, "member"));
        doAnswer(call -> {
            objectData.put(call.getArgument(1), bytes);
            return null;
        }).when(objects).copyObject(eq(sourceUrl), anyString());
        doThrow(new IllegalStateException("MinIO read timeout")).when(objects)
                .copyManagedFileTo(anyString(), any());

        assertThrows(FixedMaterialStore.ReuseMaterialMismatchException.class,
                () -> store.copyFrames(claim, source));
        assertTrue(lifecycle.manifest(row).items.stream()
                .allMatch(item -> "CANDIDATE".equals(item.candidateState) && item.settled));
    }

    @Test
    void expiredBuildCannotStartReuseCopy() {
        var store = store(clock);
        var claim = claim(store);
        var expired = store(Clock.offset(clock, java.time.Duration.ofSeconds(121)));
        String sourceUrl = objects.objectUrl("media/20/evidence-frames/source.jpg");
        var sourceFrame = new FixedMediaMaterials.FrameMaterial(1300, "a".repeat(64),
                "", "EMPTY", sourceUrl, "AVAILABLE");
        var source = new FixedMediaMaterials("s4-v2", "f".repeat(64), "text-v1", "context-v1", null,
                List.of(sourceFrame), new VideoContext("source", "", List.of()),
                new FixedMediaMaterials.InputIdentity("a".repeat(64), "YOUTUBE", "video", 1, "member"));

        assertThrows(FixedMaterialStore.MaterialCoordinationException.class,
                () -> expired.copyFrames(claim, source));
        verify(objects, never()).copyObject(anyString(), anyString());
        assertTrue(lifecycle.manifest(row).items.stream()
                .allMatch(item -> "CANDIDATE".equals(item.candidateState) && item.settled));
    }

    @Test
    void finishedAdmissionConfirmationIsScopedToTheCurrentAdmission() {
        FixedMaterialStore first = store(clock);
        String admission = first.admit(42L, "goal", AnalysisMode.GENERAL);
        var execution = first.claimExecution(42L, "goal", AnalysisMode.GENERAL, admission);
        first.finishExecution(execution);

        assertTrue(first.isFinishedAdmission(42L, "goal", AnalysisMode.GENERAL, admission));
        assertFalse(first.isFinishedAdmission(42L, "goal", AnalysisMode.GENERAL, "stale-admission"));

        String replacement = first.admit(42L, "goal", AnalysisMode.GENERAL);
        assertNotEquals(admission, replacement);
        assertFalse(first.isFinishedAdmission(42L, "goal", AnalysisMode.GENERAL, admission));
    }

    @Test
    void interactiveReadSkipsExclusiveRowLockAndUnrelatedFrameDownloads() {
        FixedMaterialStore store = store(clock);
        var claim = claim(store);
        String key = "media/42/evidence-frames/frame-" + java.util.UUID.randomUUID() + ".jpg";
        byte[] original = new byte[]{7, 8, 9};
        objectData.put(key, original);
        String token = lifecycle.reserveCandidate(42L, claim.attemptId(),
                new com.example.server.dto.MediaCleanupResource("OBJECT", objects.objectUrl(key)),
                java.time.Duration.ofSeconds(120));
        lifecycle.settleCandidate(42L, token, true);
        store.publish(claim, materialWithFrame(key, original));

        clearInvocations(media, objects);
        FixedMediaMaterials light = store.readWithoutFrameAudit(42L);

        assertNotNull(light);
        verify(media, never()).lockById(42L);
        verify(objects, never()).copyManagedFileTo(anyString(), any());
    }

    private AiService aiWithMaterials(FixedMaterialStore store) {
        row.setAiSummary("existing report");
        return new AiService(media, mock(VideoContextService.class), mock(LongVideoContextService.class),
                mock(AgentLoopService.class), mock(AgentCheckpointService.class), mock(AgentTelemetry.class),
                mock(MediaService.class), mock(TaskEventService.class), mock(ModeRegistry.class), lifecycle,
                store, mock(RetrievalSnapshotService.class));
    }

    @Test
    void missingSnapshotIsAConflictForBothMaterialChecks() {
        var store = store(clock);
        store.publish(claim(store), material());
        var ai = aiWithMaterials(store);
        assertEquals(1, objectData.size());
        objectData.clear();
        var full = assertThrows(BusinessException.class, () -> ai.requireMaterialContext(42L));
        var interactive = assertThrows(BusinessException.class, () -> ai.requireInteractiveMaterialContext(42L));
        for (var failure : List.of(full, interactive)) {
            assertEquals(409, failure.errorCode().httpStatus().value());
            assertEquals("SOURCE_CONTEXT_UNAVAILABLE", failure.reason());
        }

        doThrow(new IllegalStateException("timeout")).when(objects).copyObjectTo(anyString(), any());
        var outage = assertThrows(BusinessException.class, () -> ai.requireMaterialContext(42L));
        assertEquals(503, outage.errorCode().httpStatus().value());
        assertEquals("MATERIAL_CHECK_UNAVAILABLE", outage.reason());
    }

    @Test
    void interactiveContextSkipsFramesButFullPrecheckDistinguishesDamageFromOutage() {
        var store = store(clock);
        var claim = claim(store);
        String key = "media/42/evidence-frames/frame-" + java.util.UUID.randomUUID() + ".jpg";
        byte[] original = {7, 8, 9};
        objectData.put(key, original);
        String token = lifecycle.reserveCandidate(42L, claim.attemptId(),
                new com.example.server.dto.MediaCleanupResource("OBJECT", objects.objectUrl(key)),
                java.time.Duration.ofSeconds(120));
        lifecycle.settleCandidate(42L, token, true);
        var fixed = store.publish(claim, materialWithFrame(key, original));
        var ai = aiWithMaterials(store);

        clearInvocations(objects);
        objectData.put(key, new byte[]{1, 2, 3});
        assertEquals(fixed.fingerprint(), ai.requireInteractiveMaterialContext(42L).binding().fingerprint());
        verify(objects, never()).copyManagedFileTo(anyString(), any());
        var damaged = assertThrows(BusinessException.class, () -> ai.requireMaterialContext(42L));
        assertEquals(com.example.server.common.ErrorCode.CONFLICT, damaged.errorCode());
        assertEquals("SOURCE_CONTEXT_UNAVAILABLE", damaged.reason());

        objectData.remove(key);
        var missing = assertThrows(BusinessException.class, () -> ai.requireMaterialContext(42L));
        assertEquals(com.example.server.common.ErrorCode.CONFLICT, missing.errorCode());
        assertEquals("SOURCE_CONTEXT_UNAVAILABLE", missing.reason());

        doThrow(new IllegalStateException("timeout")).when(objects).copyManagedFileTo(anyString(), any());
        var outage = assertThrows(BusinessException.class, () -> ai.requireMaterialContext(42L));
        assertEquals(com.example.server.common.ErrorCode.SERVICE_UNAVAILABLE, outage.errorCode());
        assertEquals("MATERIAL_CHECK_UNAVAILABLE", outage.reason());
    }
}
