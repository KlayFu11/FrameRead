package com.example.server.service;

import com.example.server.dto.FixedMediaMaterials;
import com.example.server.dto.FixedMediaMaterials.*;
import com.example.server.dto.VideoContext;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class FixedMaterialFingerprintTest {
    @Test
    void preservesThePublishedS4V1FingerprintEncoding() {
        var legacy = new FixedMediaMaterials("s4-v1", null, "text-v1", "context-v1", null, List.of(),
                new VideoContext("legacy-source", "legacy-goal", List.of()));

        assertEquals("c2079b1c85e036f0abc9618ae3dbaf2536ecfe61a24839c2c501a2960a54946a",
                FixedMaterialFingerprint.calculate(legacy));
    }

    @Test
    void contentHashMatchesStandardSha256Vector() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                FixedMaterialFingerprint.sha256("abc".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }
    @Test
    void ignoresGoalsLocationsAndRejectedTrackDiagnosticsButBindsAdoptedInputAndVersions() {
        var first = materials("spoken text", "pixels-a", "visible text", "location-a", "goal-a", "text-v1");
        var moved = materials("spoken text", "pixels-a", "visible text", "location-b", "goal-b", "text-v1");
        assertEquals(FixedMaterialFingerprint.calculate(first), FixedMaterialFingerprint.calculate(moved));
        assertNotEquals(FixedMaterialFingerprint.calculate(first), FixedMaterialFingerprint.calculate(materials("different", "pixels-a", "visible text", "location-a", "goal-a", "text-v1")));
        assertNotEquals(FixedMaterialFingerprint.calculate(first), FixedMaterialFingerprint.calculate(materials("spoken text", "pixels-b", "visible text", "location-a", "goal-a", "text-v1")));
        assertNotEquals(FixedMaterialFingerprint.calculate(first), FixedMaterialFingerprint.calculate(materials("spoken text", "pixels-a", "changed OCR", "location-a", "goal-a", "text-v1")));
        assertNotEquals(FixedMaterialFingerprint.calculate(first), FixedMaterialFingerprint.calculate(materials("spoken text", "pixels-a", "visible text", "location-a", "goal-a", "text-v2")));
    }

    @Test
    void changingActualCueTimeChangesFingerprint() {
        var first = materials("spoken text", "pixels", "visible", "location", "goal", "text-v1");
        var text = new TextMaterial("SUBTITLE", "zh", "manual", "CUE", "vtt", null,
                List.of(new TextObservation(1250, 2501, "raw", "spoken text", "CUE", "VALID")), List.of());
        var shifted = new FixedMediaMaterials("s4-v2", null, "text-v1", "context-v1", text, first.frames(), first.context());
        assertNotEquals(FixedMaterialFingerprint.calculate(first), FixedMaterialFingerprint.calculate(shifted));
    }

    @Test
    void bindsInputIdentityOriginalTextAndTextSemanticsButStillIgnoresGoalAndUrls() {
        var first = materials("spoken text", "pixels-a", "visible text", "location-a", "goal-a", "text-v1");
        var identity = new FixedMediaMaterials.InputIdentity(
                "b".repeat(64), "YOUTUBE", "video-id", 2, "member-id");
        var bound = new FixedMediaMaterials(first.schemaVersion(), null, first.normalizationVersion(),
                first.contextVersion(), first.text(), first.frames(), first.context(), identity);
        assertNotEquals(FixedMaterialFingerprint.calculate(first), FixedMaterialFingerprint.calculate(bound));

        var differentOriginal = new TextMaterial(first.text().kind(), first.text().language(),
                first.text().subtitleType(), first.text().precision(), first.text().originalFormat(),
                "different original".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                first.text().observations(), first.text().attempts());
        var changedOriginal = new FixedMediaMaterials(first.schemaVersion(), null, first.normalizationVersion(),
                first.contextVersion(), differentOriginal, first.frames(), first.context());
        assertNotEquals(FixedMaterialFingerprint.calculate(first), FixedMaterialFingerprint.calculate(changedOriginal));

        var differentLanguage = new TextMaterial(first.text().kind(), "en", first.text().subtitleType(),
                first.text().precision(), first.text().originalFormat(), first.text().original(),
                first.text().observations(), first.text().attempts());
        var changedLanguage = new FixedMediaMaterials(first.schemaVersion(), null, first.normalizationVersion(),
                first.contextVersion(), differentLanguage, first.frames(), first.context());
        assertNotEquals(FixedMaterialFingerprint.calculate(first), FixedMaterialFingerprint.calculate(changedLanguage));

        var asr = new TextMaterial("ASR", null, null, "FRAGMENT", null, null,
                first.text().observations(), first.text().attempts());
        var changedKind = new FixedMediaMaterials(first.schemaVersion(), null, first.normalizationVersion(),
                first.contextVersion(), asr, first.frames(), first.context());
        assertNotEquals(FixedMaterialFingerprint.calculate(first), FixedMaterialFingerprint.calculate(changedKind));
    }

    @Test
    void bindsRawObservationAndAdoptedTrackButIgnoresRejectedDiagnostics() {
        var first = materials("spoken text", "pixels-a", "visible text", "location-a", "goal-a", "text-v1");
        var rawChanged = new TextMaterial(first.text().kind(), first.text().language(), first.text().subtitleType(),
                first.text().precision(), first.text().originalFormat(), first.text().original(),
                List.of(new TextObservation(1250, 2500, "different raw", "spoken text", "CUE", "VALID")),
                List.of(new TrackAttempt("location-b", "REJECTED")));
        var changedRaw = new FixedMediaMaterials(first.schemaVersion(), null, first.normalizationVersion(),
                first.contextVersion(), rawChanged, first.frames(), first.context());
        assertNotEquals(FixedMaterialFingerprint.calculate(first), FixedMaterialFingerprint.calculate(changedRaw));

        var adoptedChanged = new TextMaterial(first.text().kind(), first.text().language(), first.text().subtitleType(),
                first.text().precision(), first.text().originalFormat(), first.text().original(),
                first.text().observations(), List.of(new TrackAttempt("adopted-b", "ADOPTED")));
        var changedTrack = new FixedMediaMaterials(first.schemaVersion(), null, first.normalizationVersion(),
                first.contextVersion(), adoptedChanged, first.frames(), first.context());
        assertNotEquals(FixedMaterialFingerprint.calculate(first), FixedMaterialFingerprint.calculate(changedTrack));
    }

    private FixedMediaMaterials materials(String text, String imageHash, String ocr, String location, String goal, String normalization) {
        var observations = List.of(new TextObservation(1250, 2500, " raw " + text, text, "CUE", "VALID"));
        var material = new TextMaterial("SUBTITLE", "zh", "manual", "CUE", "vtt", null, observations,
                List.of(new TrackAttempt(location, "REJECTED")));
        return new FixedMediaMaterials("s4-v2", null, normalization, "context-v1", material,
                List.of(new FrameMaterial(3750, imageHash, ocr, "VALID", location, "AVAILABLE")),
                new VideoContext(location, goal, List.of()));
    }
}
