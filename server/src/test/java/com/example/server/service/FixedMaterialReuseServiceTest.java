package com.example.server.service;

import com.example.server.dto.FixedMediaMaterials;
import com.example.server.dto.VideoContext;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.MediaFileMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FixedMaterialReuseServiceTest {
    static final String SHA = "a".repeat(64);
    static final FixedMediaMaterials.TextProcessing ASR =
            new FixedMediaMaterials.TextProcessing("ALIYUN", "paraformer", "cfg", "asr-segment-60s-v1", "COMPLETE");

    final ReuseCandidateService reuse = mock(ReuseCandidateService.class);
    final MediaFileMapper media = mock(MediaFileMapper.class);
    final FixedMaterialStore materials = mock(FixedMaterialStore.class);
    final SegmentedTranscriptionService transcription = mock(SegmentedTranscriptionService.class);

    FixedMaterialReuseService service() {
        when(transcription.asrDescriptor()).thenReturn(ASR);
        return new FixedMaterialReuseService(reuse, media, materials, transcription);
    }

    static MediaFile row(Long id, Long userId, String sha, boolean deleted) {
        MediaFile row = new MediaFile();
        row.setId(id); row.setUserId(userId); row.setSourceSha256(sha); row.setDeleted(deleted);
        row.setSourceType("YOUTUBE");
        row.setSourceIdentity("{\"sourceType\":\"YOUTUBE\",\"platform\":\"YOUTUBE\",\"videoId\":\"video\",\"memberId\":\"member\"}");
        row.setFixedMaterialsFingerprint("f".repeat(64));
        return row;
    }

    static FixedMediaMaterials material(FixedMediaMaterials.TextMaterial text,
                                        List<FixedMediaMaterials.FrameMaterial> frames) {
        return material(text, frames, "YOUTUBE", null, "member");
    }

    static FixedMediaMaterials material(FixedMediaMaterials.TextMaterial text,
                                        List<FixedMediaMaterials.FrameMaterial> frames,
                                        String platform, Integer part, String memberId) {
        VideoContext context = FixedMaterialContext.compose("source", text, frames);
        return new FixedMediaMaterials("s4-v2", "f".repeat(64), "text-v1", "context-v1", text, frames,
                context, new FixedMediaMaterials.InputIdentity(SHA, platform, "video", part, memberId));
    }

    static FixedMediaMaterials.TextMaterial asr(boolean complete) {
        var processing = new FixedMediaMaterials.TextProcessing("ALIYUN", "paraformer", "cfg",
                "asr-segment-60s-v1", complete ? "COMPLETE" : "INCOMPLETE");
        return new FixedMediaMaterials.TextMaterial("ASR", null, null, "FRAGMENT", null, null,
                List.of(new FixedMediaMaterials.TextObservation(0, 1000, "raw", "raw", "FRAGMENT", "VALID")),
                List.of(), processing);
    }

    static FixedMediaMaterials.FrameMaterial frame(String url) {
        return new FixedMediaMaterials.FrameMaterial(0, "b".repeat(64), "ocr", "VALID", url, "AVAILABLE", "FRAME_PTS");
    }

    static FixedMediaMaterials.TextMaterial subtitle(String text) {
        return new FixedMediaMaterials.TextMaterial("SUBTITLE", "zh-CN", "manual", "CUE", "json",
                text.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                List.of(new FixedMediaMaterials.TextObservation(0, 1000, text, text, "CUE", "VALID")),
                List.of(new FixedMediaMaterials.TrackAttempt("track", "ADOPTED")), null);
    }

    void targetAndSource(FixedMediaMaterials sourceMaterial) {
        when(media.selectById(20L)).thenReturn(row(20L, 1L, SHA, false));
        when(reuse.materialCandidates(1L, SHA, 10L)).thenReturn(List.of(20L));
        when(materials.read(20L)).thenReturn(sourceMaterial);
    }

    @Test
    void completeAsrIsReusedBeforeRunningTranscription() {
        FixedMediaMaterials source = material(asr(true), List.of(frame("http://objects/media/20/evidence-frames/a.jpg")));
        targetAndSource(source);
        var plan = service().plan(row(10L, 1L, SHA, false));

        assertTrue(plan.available());
        var reused = service().textCandidate(plan,
                new FixedMediaMaterials.TextMaterial("NONE", null, null, "UNKNOWN", null, null, List.of(), List.of()));

        assertNotNull(reused);
        assertEquals("ASR", reused.kind());
    }

    @Test
    void currentSubtitleWinsAndIncompleteAsrIsNotReused() {
        FixedMediaMaterials source = material(asr(false), List.of(frame("http://objects/media/20/evidence-frames/a.jpg")));
        targetAndSource(source);
        var plan = service().plan(row(10L, 1L, SHA, false));

        assertNull(service().textCandidate(plan, subtitle("local")));
        assertNull(service().textCandidate(plan,
                new FixedMediaMaterials.TextMaterial("NONE", null, null, "UNKNOWN", null, null, List.of(), List.of())));
    }

    @Test
    void verifiedSubtitleFromTheSameSourceIsUsedWhenThisRunHasNoSubtitle() {
        var text = subtitle("原文");
        FixedMediaMaterials source = material(text, List.of(frame("http://objects/media/20/evidence-frames/a.jpg")));
        targetAndSource(source);
        var service = service();
        var plan = service.plan(row(10L, 1L, SHA, false));
        var none = new FixedMediaMaterials.TextMaterial("NONE", null, null, "UNKNOWN", null, null, List.of(), List.of());

        assertSame(text, service.textCandidate(plan, none));
        assertSame(source, service.wholeCandidate(plan, none));
    }

    @Test
    void processingChangeOrIncompleteFramesDisqualifiesTheWholeCandidate() {
        FixedMediaMaterials source = material(asr(true), List.of(frame("http://objects/media/20/evidence-frames/a.jpg")));
        targetAndSource(source);
        when(transcription.asrDescriptor()).thenReturn(new FixedMediaMaterials.TextProcessing(
                "ALIYUN", "other", "cfg", "asr-segment-60s-v1", "COMPLETE"));
        var service = new FixedMaterialReuseService(reuse, media, materials, transcription);
        var plan = service.plan(row(10L, 1L, SHA, false));

        assertNull(service.wholeCandidate(plan,
                new FixedMediaMaterials.TextMaterial("NONE", null, null, "UNKNOWN", null, null, List.of(), List.of())));
    }

    @Test
    void equivalentSubtitleWithCompleteFramesIsCopied() {
        var text = subtitle("原文");
        FixedMediaMaterials source = material(text, List.of(frame("http://objects/media/20/evidence-frames/a.jpg")));
        targetAndSource(source);
        var service = service();
        var plan = service.plan(row(10L, 1L, SHA, false));

        assertSame(source, service.wholeCandidate(plan, text));
    }

    @Test
    void knownDifferentPartOrMemberCannotReuseSameByteCandidate() {
        var text = subtitle("原文");
        FixedMediaMaterials source = material(text, List.of(frame("http://objects/media/20/evidence-frames/a.jpg")),
                "BILIBILI", 1, "member");
        targetAndSource(source);
        MediaFile sourceRow = row(20L, 1L, SHA, false);
        sourceRow.setSourceType("BILIBILI");
        sourceRow.setSourceIdentity("{\"platform\":\"BILIBILI\",\"videoId\":\"video\",\"part\":1,\"memberId\":\"member\"}");
        when(media.selectById(20L)).thenReturn(sourceRow);
        MediaFile target = row(10L, 1L, SHA, false);
        target.setSourceType("BILIBILI");
        target.setSourceIdentity("{\"platform\":\"BILIBILI\",\"videoId\":\"video\",\"part\":2,\"memberId\":\"member\"}");

        assertFalse(service().plan(target).available());

        target.setSourceIdentity("{\"platform\":\"BILIBILI\",\"videoId\":\"video\",\"part\":1,\"memberId\":\"other-member\"}");
        assertFalse(service().plan(target).available());

        target.setSourceIdentity(sourceRow.getSourceIdentity());
        assertTrue(service().plan(target).available());
    }

    @Test
    void differentPlatformsMayReuseWhenBytesMatch() {
        var text = subtitle("原文");
        FixedMediaMaterials source = material(text, List.of(frame("http://objects/media/20/evidence-frames/a.jpg")),
                "YOUTUBE", null, "member");
        targetAndSource(source);
        MediaFile target = row(10L, 1L, SHA, false);
        target.setSourceType("BILIBILI");
        target.setSourceIdentity("{\"platform\":\"BILIBILI\",\"videoId\":\"video\",\"part\":2,\"memberId\":\"bili-member\"}");

        assertTrue(service().plan(target).available());
    }

    @Test
    void legacyUnknownSourceCannotReuseEvenWithSameDigest() {
        var text = subtitle("原文");
        FixedMediaMaterials source = material(text, List.of(frame("http://objects/media/20/evidence-frames/a.jpg")));
        targetAndSource(source);
        MediaFile target = row(10L, 1L, SHA, false);
        target.setSourceType("LEGACY_UNKNOWN");

        assertFalse(service().plan(target).available());
    }

    @Test
    void candidatesFromAnotherUserOrDeletedMediaAreIgnored() {
        FixedMediaMaterials source = material(asr(true), List.of(frame("http://objects/media/20/evidence-frames/a.jpg")));
        when(reuse.materialCandidates(1L, SHA, 10L)).thenReturn(List.of(20L));
        when(media.selectById(20L)).thenReturn(row(20L, 2L, SHA, false));
        when(materials.read(20L)).thenReturn(source);

        assertFalse(service().plan(row(10L, 1L, SHA, false)).available());

        when(media.selectById(20L)).thenReturn(row(20L, 1L, SHA, true));
        assertFalse(service().plan(row(10L, 1L, SHA, false)).available());
    }

    @Test
    void mediaWithoutSourceDigestNeverQueriesCandidates() {
        var plan = service().plan(row(10L, 1L, null, false));

        assertFalse(plan.available());
        verifyNoInteractions(reuse, media, materials);
    }
}
