package com.example.server.service;

import com.example.server.dto.FixedMediaMaterials;
import com.example.server.dto.VideoContext;
import com.example.server.entity.MediaFile;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class FixedMaterialReuseIdentityTest {
    static final FixedMediaMaterials.TextProcessing ASR =
            new FixedMediaMaterials.TextProcessing("ALIYUN", "paraformer", "cfg", "asr-segment-60s-v1", "COMPLETE");

    static FixedMediaMaterials.TextMaterial asrText(FixedMediaMaterials.TextProcessing processing) {
        return new FixedMediaMaterials.TextMaterial("ASR", null, null, "FRAGMENT", null, null,
                List.of(new FixedMediaMaterials.TextObservation(0, 1000, "raw", "raw", "FRAGMENT", "VALID")),
                List.of(), processing);
    }

    static FixedMediaMaterials.FrameMaterial frame(String url) {
        return new FixedMediaMaterials.FrameMaterial(0, "a".repeat(64), "ocr", "VALID", url, "AVAILABLE", "FRAME_PTS");
    }

    static FixedMediaMaterials material(String sourceSha, String frameUrl,
                                        FixedMediaMaterials.TextMaterial text) {
        List<FixedMediaMaterials.FrameMaterial> frames = List.of(frame(frameUrl));
        VideoContext context = FixedMaterialContext.compose("source", text, frames);
        return new FixedMediaMaterials("s4-v2", "f".repeat(64), "text-v1", "context-v1", text, frames,
                context, new FixedMediaMaterials.InputIdentity(sourceSha, "YOUTUBE", "video", 1, "member"));
    }

    @Test
    void contentKeyIgnoresSourceIdentityAndObjectLocation() {
        var left = material("a".repeat(64), "http://objects/media/1/evidence-frames/a.jpg", asrText(ASR));
        var right = material("b".repeat(64), "http://objects/media/2/evidence-frames/b.jpg", asrText(ASR));

        assertEquals(FixedMaterialReuseIdentity.contentKey(left), FixedMaterialReuseIdentity.contentKey(right));
    }

    @Test
    void contentKeyChangesWhenTextOrOcrChanges() {
        var base = material("a".repeat(64), "http://objects/media/1/evidence-frames/a.jpg", asrText(ASR));
        var changedText = material("a".repeat(64), "http://objects/media/1/evidence-frames/a.jpg",
                new FixedMediaMaterials.TextMaterial("ASR", null, null, "FRAGMENT", null, null,
                        List.of(new FixedMediaMaterials.TextObservation(0, 1000, "other", "other", "FRAGMENT", "VALID")),
                        List.of(), ASR));

        assertNotEquals(FixedMaterialReuseIdentity.contentKey(base), FixedMaterialReuseIdentity.contentKey(changedText));
    }

    @Test
    void contentKeyChangesWhenAdoptedSubtitleTrackChanges() {
        var baseText = new FixedMediaMaterials.TextMaterial("SUBTITLE", "zh-CN", "manual", "CUE", "json",
                "caption".getBytes(StandardCharsets.UTF_8),
                List.of(new FixedMediaMaterials.TextObservation(0, 1000, "caption", "caption", "CUE", "VALID")),
                List.of(new FixedMediaMaterials.TrackAttempt("track-a", "ADOPTED")), null);
        var otherTrack = new FixedMediaMaterials.TextMaterial("SUBTITLE", "zh-CN", "manual", "CUE", "json",
                "caption".getBytes(StandardCharsets.UTF_8), baseText.observations(),
                List.of(new FixedMediaMaterials.TrackAttempt("track-b", "ADOPTED")), null);

        assertNotEquals(FixedMaterialReuseIdentity.contentKey(material("a".repeat(64), "a", baseText)),
                FixedMaterialReuseIdentity.contentKey(material("a".repeat(64), "a", otherTrack)));
        assertFalse(FixedMaterialReuseIdentity.equivalentText(baseText, otherTrack));
    }

    @Test
    void inputIdentityRequiresSameBytesButAllowsCrossPlatformAndRejectsKnownMemberConflict() {
        var youtube = new FixedMediaMaterials.InputIdentity("a".repeat(64), "YOUTUBE", "video", null, "yt");
        var bilibili = new FixedMediaMaterials.InputIdentity("a".repeat(64), "BILIBILI", "video", 2, "cid");
        var otherPart = new FixedMediaMaterials.InputIdentity("a".repeat(64), "BILIBILI", "video", 1, "cid");
        var otherMember = new FixedMediaMaterials.InputIdentity("a".repeat(64), "BILIBILI", "video", 2, "cid-2");
        var otherBytes = new FixedMediaMaterials.InputIdentity("b".repeat(64), "YOUTUBE", "video", null, "yt");

        assertTrue(FixedMaterialReuseIdentity.compatibleInputs(youtube, bilibili));
        assertFalse(FixedMaterialReuseIdentity.compatibleInputs(bilibili, otherPart));
        assertFalse(FixedMaterialReuseIdentity.compatibleInputs(bilibili, otherMember));
        assertFalse(FixedMaterialReuseIdentity.compatibleInputs(youtube, otherBytes));
        assertFalse(FixedMaterialReuseIdentity.compatibleInputs(youtube,
                new FixedMediaMaterials.InputIdentity("a".repeat(64), "LEGACY_UNKNOWN", null, null, null)));
    }

    @Test
    void readInputIdentityRejectsLegacyOrMissingProofAndPreservesLocalUpload() throws Exception {
        ObjectMapper json = new ObjectMapper();
        MediaFile local = new MediaFile();
        local.setSourceSha256("a".repeat(64));
        local.setSourceType("LOCAL");
        MediaFile legacy = new MediaFile();
        legacy.setSourceSha256("a".repeat(64));
        legacy.setSourceType("LEGACY_UNKNOWN");
        MediaFile missing = new MediaFile();
        missing.setSourceSha256("a".repeat(64));
        MediaFile platform = new MediaFile();
        platform.setSourceSha256("a".repeat(64));
        platform.setSourceType("BILIBILI");
        platform.setSourceIdentity("{\"platform\":\"BILIBILI\",\"videoId\":\"video\",\"part\":2,\"memberId\":\"cid\"}");

        assertEquals("LOCAL", FixedMaterialReuseIdentity.readInputIdentity(local, json).platform());
        assertNull(FixedMaterialReuseIdentity.readInputIdentity(legacy, json));
        assertNull(FixedMaterialReuseIdentity.readInputIdentity(missing, json));
        assertEquals(2, FixedMaterialReuseIdentity.readInputIdentity(platform, json).part());
    }

    @Test
    void subtitleTextIsEquivalentOnlyWithTheSameOriginalAndObservations() {
        String original = "{\"body\":[]}";
        var text = new FixedMediaMaterials.TextMaterial("SUBTITLE", "zh-CN", "manual", "CUE", "json",
                original.getBytes(StandardCharsets.UTF_8),
                List.of(new FixedMediaMaterials.TextObservation(1000, 2000, "原文", "原文", "CUE", "VALID")),
                List.of(), null);
        var same = new FixedMediaMaterials.TextMaterial("SUBTITLE", "zh-CN", "manual", "CUE", "json",
                original.getBytes(StandardCharsets.UTF_8),
                List.of(new FixedMediaMaterials.TextObservation(1000, 2000, "原文", "原文", "CUE", "VALID")),
                List.of(), null);
        var otherTrack = new FixedMediaMaterials.TextMaterial("SUBTITLE", "en", "manual", "CUE", "json",
                original.getBytes(StandardCharsets.UTF_8), same.observations(), List.of(), null);

        assertTrue(FixedMaterialReuseIdentity.equivalentText(text, same));
        assertFalse(FixedMaterialReuseIdentity.equivalentText(text, otherTrack));
    }

    @Test
    void incompleteAsrIsNotReusable() {
        assertTrue(FixedMaterialReuseIdentity.completeAsr(asrText(ASR)));
        assertFalse(FixedMaterialReuseIdentity.completeAsr(asrText(new FixedMediaMaterials.TextProcessing(
                "ALIYUN", "paraformer", "cfg", "asr-segment-60s-v1", "INCOMPLETE"))));
        assertFalse(FixedMaterialReuseIdentity.completeAsr(asrText(null)));
        assertFalse(FixedMaterialReuseIdentity.completeAsr(null));
        assertTrue(FixedMaterialReuseIdentity.completeAsr(asrText(
                new FixedMediaMaterials.TextProcessing("ALIYUN", "", "cfg", "asr-segment-60s-v1", "COMPLETE"))));
        assertFalse(FixedMaterialReuseIdentity.completeAsr(asrText(
                new FixedMediaMaterials.TextProcessing("ALIYUN", null, "cfg", "asr-segment-60s-v1", "COMPLETE"))));
        assertFalse(FixedMaterialReuseIdentity.completeAsr(new FixedMediaMaterials.TextMaterial(
                "ASR", null, null, "FRAGMENT", null, null, List.of(), List.of(), ASR)));
    }

    @Test
    void asrProcessingMustMatchProviderModelConfigAndSegmentRule() {
        var current = asrText(ASR);
        var changedModel = asrText(new FixedMediaMaterials.TextProcessing(
                "ALIYUN", "other", "cfg", "asr-segment-60s-v1", "COMPLETE"));
        var changedRule = asrText(new FixedMediaMaterials.TextProcessing(
                "ALIYUN", "paraformer", "cfg", "asr-segment-30s-v2", "COMPLETE"));

        assertTrue(FixedMaterialReuseIdentity.equivalentText(current, current));
        assertFalse(FixedMaterialReuseIdentity.equivalentText(current, changedModel));
        assertFalse(FixedMaterialReuseIdentity.equivalentText(current, changedRule));
    }

    @Test
    void framesMustBeCompleteAndAvailable() {
        assertTrue(FixedMaterialReuseIdentity.completeFrames(List.of(frame("http://objects/a.jpg"))));
        assertFalse(FixedMaterialReuseIdentity.completeFrames(List.of()));
        assertFalse(FixedMaterialReuseIdentity.completeFrames(List.of(
                new FixedMediaMaterials.FrameMaterial(0, "a".repeat(64), "ocr", "VALID",
                        null, "WRITE_UNKNOWN", "FRAME_PTS"))));
    }
}
