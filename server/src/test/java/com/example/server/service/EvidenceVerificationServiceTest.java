package com.example.server.service;

import com.example.server.dto.AnalysisResult;
import com.example.server.dto.VideoContext;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EvidenceVerificationServiceTest {

    private final EvidenceVerificationService service = new EvidenceVerificationService();

    @Test
    void rejectsUnknownSourcesEvenWhenTheyContainAValidSourceName() {
        for (String source : List.of("NOT_ASR", "OCR_GUESS", "ASR+WEB", "UNKNOWN_ASR_OCR")) {
            assertFalse(service.supported(context, new AnalysisResult.Evidence(
                    125_000, source, "前序遍历", "遍历")), source);
        }
    }

    @Test
    void acceptsOnlyDeclaredSourcesAndHonorsExclusiveSegmentEnd() {
        for (String source : List.of("OCR", "LEGACY_UNKNOWN")) {
            assertTrue(service.supported(context, new AnalysisResult.Evidence(
                    120_000, source, "前序遍历", "遍历")), source);
            assertFalse(service.supported(context, new AnalysisResult.Evidence(
                    180_000, source, "前序遍历", "遍历")), source);
        }
    }

    @Test
    void boundSubtitleAndAsrEvidenceMustAgreeWithTheActualTextSource() {
        VideoContext subtitle = context.bind(new VideoContext.MaterialBinding("a".repeat(64), "fixed", "PLATFORM_SUBTITLE", "CUE"));
        VideoContext asr = context.bind(new VideoContext.MaterialBinding("b".repeat(64), "fixed", "ASR", "FRAGMENT"));
        for (String source : List.of("ASR", "ASR+OCR", "asr")) {
            assertFalse(service.supported(subtitle, new AnalysisResult.Evidence(125_000, source, "前序遍历", "遍历")));
            assertTrue(service.supported(asr, new AnalysisResult.Evidence(125_000, source, "前序遍历", "遍历")));
        }
        for (String source : List.of("PLATFORM_SUBTITLE", "PLATFORM_SUBTITLE+OCR")) {
            assertTrue(service.supported(subtitle, new AnalysisResult.Evidence(125_000, source, "前序遍历", "遍历")));
            assertFalse(service.supported(asr, new AnalysisResult.Evidence(125_000, source, "前序遍历", "遍历")));
        }
    }

    @Test
    void productionSubtitleKindIsNormalizedBeforeEvidenceVerification() {
        VideoContext subtitle = context.bind(new VideoContext.MaterialBinding(
                "a".repeat(64), "fixed", "SUBTITLE", "CUE"));

        assertTrue(service.supported(subtitle,
                new AnalysisResult.Evidence(125_000, "PLATFORM_SUBTITLE", "前序遍历", "遍历")));
        assertFalse(service.supported(subtitle,
                new AnalysisResult.Evidence(125_000, "ASR", "前序遍历", "遍历")));
    }

    @Test
    void legacyContextCannotClaimAnAsrOrSubtitleOrigin() {
        for (String source : List.of("ASR", "ASR+OCR", "PLATFORM_SUBTITLE", "PLATFORM_SUBTITLE+OCR")) {
            assertFalse(service.supported(context, new AnalysisResult.Evidence(125_000, source, "前序遍历", "遍历")));
        }
        assertTrue(service.supported(context, new AnalysisResult.Evidence(125_000, "LEGACY_UNKNOWN", "前序遍历", "遍历")));
    }

    @Test
    void verifiesPointFrameEvidenceAtItsExactTimestamp() {
        VideoContext pointContext = new VideoContext(
                "lesson.mp4", "总结课程", List.of(new VideoContext.VideoSegment(
                250_000, 250_000, "", List.of("流程图"), List.of("/media/frame/250000"))));

        assertTrue(service.timestampCovered(pointContext,
                new AnalysisResult.Evidence(250_000, "OCR", "流程图", "画面")));
        assertTrue(service.supported(pointContext,
                new AnalysisResult.Evidence(250_000, "OCR", "流程图", "画面")));
        assertFalse(service.timestampCovered(pointContext,
                new AnalysisResult.Evidence(250_001, "OCR", "流程图", "画面")));
    }
    private final VideoContext context = new VideoContext(
            "lesson.mp4",
            "总结课程",
            List.of(new VideoContext.VideoSegment(
                    120_000,
                    180_000,
                    "接下来讲解二叉树的前序遍历",
                    List.of("前序遍历：根节点、左子树、右子树"),
                    List.of("frame_000125.jpg"))));

    @Test
    void acceptsVerbatimEvidenceAtTheDeclaredTimestamp() {
        AnalysisResult.Evidence evidence = new AnalysisResult.Evidence(
                125_000, "OCR", "根节点、左子树、右子树", "前序遍历顺序");

        assertTrue(service.supported(context, evidence));
        assertTrue(service.supportsClaim(context, "前序遍历顺序", evidence));
    }

    @Test
    void rejectsTextThatOnlyLooksSimilarToTheSource() {
        AnalysisResult.Evidence evidence = new AnalysisResult.Evidence(
                125_000, "OCR", "根节点左子树不存在，因此应跳过", "前序遍历顺序");

        assertFalse(service.supported(context, evidence));
    }
}
