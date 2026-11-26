package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisResult;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.dto.TaskStage;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.MediaFileMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ReportReuseServiceTest {
    static final String FINGERPRINT = "f".repeat(64);

    final ReuseCandidateService reuse = mock(ReuseCandidateService.class);
    final MediaFileMapper media = mock(MediaFileMapper.class);
    final AnalysisWorkService work = mock(AnalysisWorkService.class);
    final AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);

    ReportReuseService service() {
        return new ReportReuseService(reuse, media, work, checkpoints, new ObjectMapper());
    }

    static MediaFile target() {
        MediaFile row = new MediaFile();
        row.setId(10L); row.setUserId(1L);
        row.setSourceType("LOCAL");
        row.setSourceSha256("a".repeat(64));
        row.setFixedMaterialsFingerprint(FINGERPRINT);
        return row;
    }

    static MediaFile source(boolean deleted) {
        MediaFile row = new MediaFile();
        row.setId(20L); row.setUserId(1L); row.setDeleted(deleted);
        row.setSourceType("LOCAL");
        row.setSourceSha256("a".repeat(64));
        row.setFixedMaterialsFingerprint(FINGERPRINT);
        return row;
    }

    static AgentState report() {
        return new AgentState("goal", null,
                new AnalysisResult("title", List.of(), List.of(), List.of(), List.of()), null, 1);
    }

    static AnalysisWorkService.Work completed() {
        AnalysisWorkService.Work work = new AnalysisWorkService.Work();
        work.stage = TaskStage.COMPLETED;
        work.action = AnalysisTaskMsg.START_ANALYSIS;
        work.resultAction = AnalysisTaskMsg.START_ANALYSIS;
        work.completionId = "completion-1";
        work.resultContentKey = "content";
        work.resultRuleVersion = "rules";
        work.resultFingerprint = FINGERPRINT;
        return work;
    }

    void candidate(AnalysisWorkService.Work work) {
        when(media.selectById(10L)).thenReturn(target());
        when(reuse.reportCandidates(1L, "goal", AnalysisMode.GENERAL, 10L)).thenReturn(List.of(20L));
        when(media.selectById(20L)).thenReturn(source(false));
        when(this.work.current(20L, "goal", AnalysisMode.GENERAL)).thenReturn(work);
        when(checkpoints.loadReportView(20L, "goal", AnalysisMode.GENERAL))
                .thenReturn(new AgentCheckpointService.ReportView(report(), work.completionId));
    }

    @Test
    void qualifiedOrdinaryReportIsReturnedWithItsCompletionIdentity() {
        candidate(completed());

        var found = service().find(target(), "goal", AnalysisMode.GENERAL, "content", "rules");

        assertNotNull(found);
        assertEquals(20L, found.sourceMediaId());
        assertEquals("title", found.report().result().title());
    }

    @Test
    void staleTargetRowIsRefreshedBeforeCheckingPublishedMaterials() {
        candidate(completed());
        MediaFile stale = target();
        stale.setFixedMaterialsFingerprint(null);

        assertNotNull(service().find(stale, "goal", AnalysisMode.GENERAL, "content", "rules"));
        verify(media).selectById(10L);
    }

    @Test
    void ordinaryReportQueuedForRevisionRemainsEligibleUntilTheReset() {
        var queued = completed();
        queued.action = AnalysisTaskMsg.REVISE_ANALYSIS;
        queued.stage = TaskStage.DISPATCH_PENDING;
        queued.resultAction = AnalysisTaskMsg.START_ANALYSIS;
        candidate(queued);

        assertNotNull(service().find(target(), "goal", AnalysisMode.GENERAL, "content", "rules"));
    }

    @Test
    void revisionResultIsNeverAReuseCandidate() {
        var work = completed();
        work.action = AnalysisTaskMsg.REVISE_ANALYSIS;
        work.resultAction = AnalysisTaskMsg.REVISE_ANALYSIS;
        candidate(work);

        assertNull(service().find(target(), "goal", AnalysisMode.GENERAL, "content", "rules"));
    }

    @Test
    void ruleContentOrCompletionMismatchIsNotACandidate() {
        candidate(completed());

        assertNull(service().find(target(), "goal", AnalysisMode.GENERAL, "content", "other-rules"));
        assertNull(service().find(target(), "goal", AnalysisMode.GENERAL, "other-content", "rules"));

        var stale = completed();
        stale.completionId = "completion-2";
        candidate(stale);
        when(checkpoints.loadReportView(20L, "goal", AnalysisMode.GENERAL))
                .thenReturn(new AgentCheckpointService.ReportView(report(), "completion-1"));
        assertNull(service().find(target(), "goal", AnalysisMode.GENERAL, "content", "rules"));
    }

    @Test
    void deletedOrReplacedSourceIsNotACandidate() {
        candidate(completed());
        when(media.selectById(20L)).thenReturn(source(true));
        assertNull(service().find(target(), "goal", AnalysisMode.GENERAL, "content", "rules"));

        candidate(completed());
        var replaced = completed();
        replaced.resultFingerprint = "0".repeat(64);
        when(work.current(20L, "goal", AnalysisMode.GENERAL)).thenReturn(replaced);
        assertNull(service().find(target(), "goal", AnalysisMode.GENERAL, "content", "rules"));
    }

    @Test
    void missingReportPayloadFallsBackToNormalProcessing() {
        candidate(completed());
        when(checkpoints.loadReportView(20L, "goal", AnalysisMode.GENERAL)).thenReturn(null);

        assertNull(service().find(target(), "goal", AnalysisMode.GENERAL, "content", "rules"));
    }

    @Test
    void differentSourceDigestIsNotAReportCandidate() {
        candidate(completed());
        MediaFile differentSource = source(false);
        differentSource.setSourceSha256("b".repeat(64));
        when(media.selectById(20L)).thenReturn(differentSource);

        assertNull(service().find(target(), "goal", AnalysisMode.GENERAL, "content", "rules"));
    }

    @Test
    void knownDifferentPartIsNotAReportCandidateEvenWhenTheDigestAndContentMatch() {
        candidate(completed());
        MediaFile target = target();
        MediaFile source = source(false);
        target.setSourceType("BILIBILI");
        source.setSourceType("BILIBILI");
        target.setSourceIdentity("{\"platform\":\"BILIBILI\",\"videoId\":\"video\",\"part\":2,\"memberId\":\"22\"}");
        source.setSourceIdentity("{\"platform\":\"BILIBILI\",\"videoId\":\"video\",\"part\":1,\"memberId\":\"11\"}");
        when(media.selectById(10L)).thenReturn(target);
        when(media.selectById(20L)).thenReturn(source);

        assertNull(service().find(target, "goal", AnalysisMode.GENERAL, "content", "rules"));
    }

    @Test
    void missingSourceOrAuthoritativeTargetDigestIsNotAReportCandidate() {
        candidate(completed());
        MediaFile missingSource = source(false);
        missingSource.setSourceSha256(null);
        when(media.selectById(20L)).thenReturn(missingSource);
        assertNull(service().find(target(), "goal", AnalysisMode.GENERAL, "content", "rules"));

        candidate(completed());
        MediaFile missingTarget = target();
        missingTarget.setSourceSha256(" ");
        when(media.selectById(10L)).thenReturn(missingTarget);
        assertNull(service().find(missingTarget, "goal", AnalysisMode.GENERAL, "content", "rules"));
        verify(reuse, times(1)).reportCandidates(1L, "goal", AnalysisMode.GENERAL, 10L);
    }
}
