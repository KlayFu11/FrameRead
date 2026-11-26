package com.example.server.service;

import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.AgentCheckpointMapper;
import com.example.server.mapper.MediaFileMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AnalysisWorkServiceTest {

    private AnalysisWorkService work;

    @BeforeEach
    void setup() {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        when(mapper.lockById(anyLong())).thenAnswer(call -> mediaRow(call.getArgument(0)));
        AgentCheckpointMapper rows = mock(AgentCheckpointMapper.class);
        Map<String, String> persisted = new HashMap<>();
        when(rows.findPayload(anyLong(), anyString())).thenAnswer(call ->
                persisted.get(call.getArgument(0) + ":" + call.getArgument(1)));
        doAnswer(call -> persisted.put(call.getArgument(0) + ":" + call.getArgument(1), call.getArgument(3)))
                .when(rows).upsert(anyLong(), anyString(), anyString(), anyString());
        doAnswer(call -> persisted.put(call.getArgument(0) + ":" + call.getArgument(1), call.getArgument(3)))
                .when(rows).upsertDue(anyLong(), anyString(), anyString(), anyString(), any());
        PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        work = new AnalysisWorkService(mapper, rows, new ObjectMapper(), transactions);
    }

    @Test
    void admissionHookCanReadItsOwnIdBeforeRevisionStaging() {
        AnalysisTaskMsg message = message(AnalysisTaskMsg.REVISE_ANALYSIS);
        AtomicReference<String> observed = new AtomicReference<>();

        assertEquals(AnalysisWorkService.Admission.CREATED,
                work.admit(message, () -> false, () -> observed.set(message.getAdmissionId())));

        assertNotNull(observed.get());
        assertEquals(observed.get(), work.current(7L, "goal", AnalysisMode.GENERAL).admissionId);
    }

    @Test
    void completionCreatesANewReportIdentityAndRevisionInheritsItUntilTheNextCompletion() {
        AnalysisTaskMsg first = message(AnalysisTaskMsg.START_ANALYSIS);
        work.admit(first, () -> false, () -> {});
        var execution = work.claim(first, () -> {});
        work.bindInput(execution, "fingerprint");
        work.completeWithSummary(execution, () -> 3L);

        String completed = work.reportCompletionId(7L, "goal", AnalysisMode.GENERAL);
        assertNotNull(completed);

        AnalysisTaskMsg revision = message(AnalysisTaskMsg.REVISE_ANALYSIS);
        assertEquals(AnalysisWorkService.Admission.CREATED, work.admit(revision, () -> false, () -> {}));
        assertNotEquals(first.getAdmissionId(), revision.getAdmissionId());
        assertEquals(completed, work.reportCompletionId(7L, "goal", AnalysisMode.GENERAL));

        var revised = work.claim(revision, () -> {});
        work.bindInput(revised, "fingerprint");
        work.completeWithSummary(revised, () -> 4L);

        String next = work.reportCompletionId(7L, "goal", AnalysisMode.GENERAL);
        assertNotNull(next);
        assertNotEquals(completed, next);
    }

    @Test
    void admissionTransactionRechecksTheSeenReportIdentity() {
        AnalysisTaskMsg first = message(AnalysisTaskMsg.START_ANALYSIS);
        work.admit(first, () -> false, () -> {});
        var execution = work.claim(first, () -> {});
        work.bindInput(execution, "fingerprint");
        work.completeWithSummary(execution, () -> 3L);
        String completed = work.reportCompletionId(7L, "goal", AnalysisMode.GENERAL);
        String completedAdmission = work.current(7L, "goal", AnalysisMode.GENERAL).admissionId;

        AnalysisTaskMsg stale = message(AnalysisTaskMsg.REVISE_ANALYSIS);
        var error = assertThrows(com.example.server.exception.BusinessException.class,
                () -> work.admit(stale, () -> false, () -> { },
                        new AnalysisWorkService.ExpectedReport("goal", AnalysisMode.GENERAL, "stale")));
        assertEquals("REPORT_CHANGED", error.reason());
        assertEquals(completedAdmission, work.current(7L, "goal", AnalysisMode.GENERAL).admissionId);

        AnalysisTaskMsg revision = message(AnalysisTaskMsg.REVISE_ANALYSIS);
        assertEquals(AnalysisWorkService.Admission.CREATED, work.admit(revision, () -> false, () -> { },
                new AnalysisWorkService.ExpectedReport("goal", AnalysisMode.GENERAL, completed)));
        assertNotEquals(completedAdmission, work.current(7L, "goal", AnalysisMode.GENERAL).admissionId);
    }

    @Test
    void appliedRevisionFactSurvivesRepeatStartOfTheSameAdmission() {
        AnalysisTaskMsg revision = message(AnalysisTaskMsg.REVISE_ANALYSIS);
        work.admit(revision, () -> false, () -> {});
        var execution = work.claim(revision, () -> {});
        assertTrue(work.revisionNeedsApply(execution));

        work.applyRevision(execution, ignored -> { });

        assertFalse(work.revisionNeedsApply(execution));
    }

    @Test
    void routeIsFixedBeforeDerivationAndCompletionRecordsReportQualification() {
        AnalysisTaskMsg message = message(AnalysisTaskMsg.START_ANALYSIS);
        work.admit(message, () -> false, () -> {});
        var execution = work.claim(message, () -> {});
        work.bindInput(execution, "fingerprint");

        assertEquals("LOCAL", work.markRoute(execution, "LOCAL"));
        assertEquals("LOCAL", work.markRoute(execution, "REPORT_REUSE"));
        assertEquals("LOCAL", work.route(execution));

        work.completeWithSummary(execution, "rules-v1", "content-key", () -> 7L);

        var completed = work.current(7L, "goal", AnalysisMode.GENERAL);
        assertEquals(AnalysisTaskMsg.START_ANALYSIS, completed.resultAction);
        assertEquals("fingerprint", completed.resultFingerprint);
        assertEquals("content-key", completed.resultContentKey);
        assertEquals("rules-v1", completed.resultRuleVersion);
        assertEquals(7L, completed.completionSequence);
        assertNotNull(completed.completionId);
    }

    @Test
    void reportReuseCanBePersistentlyDowngradedWhenItsCandidateDisappears() {
        AnalysisTaskMsg message = message(AnalysisTaskMsg.START_ANALYSIS);
        work.admit(message, () -> false, () -> {});
        var execution = work.claim(message, () -> {});
        work.bindInput(execution, "fingerprint");

        assertEquals("REPORT_REUSE", work.markRoute(execution, "REPORT_REUSE"));
        assertEquals("LOCAL", work.markRoute(execution, "LOCAL"));
        assertEquals("LOCAL", work.route(execution));
    }

    @Test
    void revisionQueuedKeepsTheOrdinaryReportQualificationUntilApplied() {
        AnalysisTaskMsg message = message(AnalysisTaskMsg.START_ANALYSIS);
        work.admit(message, () -> false, () -> {});
        var execution = work.claim(message, () -> {});
        work.bindInput(execution, "fingerprint");
        work.completeWithSummary(execution, "rules", "content", () -> 1L);

        AnalysisTaskMsg revision = message(AnalysisTaskMsg.REVISE_ANALYSIS);
        work.admit(revision, () -> false, () -> {});
        var queued = work.current(7L, "goal", AnalysisMode.GENERAL);
        assertEquals(AnalysisTaskMsg.START_ANALYSIS, queued.resultAction);
        assertEquals("content", queued.resultContentKey);

        var revised = work.claim(revision, () -> {});
        work.applyRevision(revised, () -> { });
        var reset = work.current(7L, "goal", AnalysisMode.GENERAL);
        assertNull(reset.resultAction);
        assertNull(reset.resultFingerprint);
        assertNull(reset.resultContentKey);
        assertNull(reset.resultRuleVersion);
    }

    private MediaFile mediaRow(Long id) {
        MediaFile row = new MediaFile();
        row.setId(id);
        row.setUserId(1L);
        row.setFixedMaterialsFingerprint("fingerprint");
        return row;
    }

    private AnalysisTaskMsg message(String action) {
        return new AnalysisTaskMsg(7L, action, "media-7", "goal", AnalysisMode.GENERAL.name());
    }
}
