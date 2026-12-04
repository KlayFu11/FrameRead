package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisResult;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.dto.TaskStage;
import com.example.server.dto.TaskStatus;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.AgentCheckpointMapper;
import com.example.server.mapper.AnalysisScopeDirectoryMapper;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.utils.AnalysisTaskKeys;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@SpringJUnitConfig(MediaLifecycleMysqlIntegrationTest.Config.class)
@EnabledIfEnvironmentVariable(named = "S6_MYSQL_INTEGRATION", matches = "true")
class AnalysisScopeDirectoryMysqlIntegrationTest {
    @Autowired MediaFileMapper media;
    @Autowired AgentCheckpointMapper checkpoints;
    @Autowired AnalysisScopeDirectoryMapper directoryMapper;
    @Autowired AgentCheckpointService checkpointService;
    @Autowired MediaLifecycleService lifecycle;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;

    private final List<Long> fixtures = new ArrayList<>();
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-24T00:00:00Z"), ZoneOffset.UTC);

    @AfterEach
    void removeFixtures() {
        for (Long id : fixtures) {
            checkpoints.deleteByMediaId(id);
            jdbc.update("DELETE FROM media_files WHERE id = ?", id);
        }
    }

    @Test
    void directoryPrefersActiveThenReadableScopesAndPreservesVerifiedLegacyAlias() throws Exception {
        Long id = fixture();
        saveWork(id, "waiting", AnalysisMode.CREATION, TaskStage.DISPATCH_PENDING, false, true, 700);
        saveWork(id, "active", AnalysisMode.LEARNING, TaskStage.RETRYING, true, true, 800);
        saveWork(id, "complete", AnalysisMode.REVIEW, TaskStage.COMPLETED, true, false, 900);
        saveResult(id, "goal:" + AnalysisTaskKeys.goalDigest("complete", AnalysisMode.REVIEW) + ":result", "complete");

        String alias = "REVIEW\u241Fgoal";
        saveResult(id, "goal:54b2b5fe74082e71a0452ce641311933add971e73d350987b8a42157b750f876:result", alias);
        saveResult(id, "goal:" + "f".repeat(64) + ":result", "unverified");
        saveResult(id, "goal:" + AnalysisTaskKeys.legacyGoalDigest("suppressed", AnalysisMode.GENERAL) + ":result", "suppressed");
        checkpointService.suppressLegacyResult(id, "suppressed", AnalysisMode.GENERAL);
        saveResult(fixture(), "goal:" + AnalysisTaskKeys.legacyGoalDigest("other media", AnalysisMode.GENERAL) + ":result", "other media");

        AnalysisScopeDirectory directory = directory();
        var first = directory.list(id, 1, 2);
        var second = directory.list(id, 2, 2);

        assertEquals(List.of(
                new AnalysisScopeDirectory.Entry("waiting", AnalysisMode.CREATION, TaskStatus.State.QUEUED, false),
                new AnalysisScopeDirectory.Entry("active", AnalysisMode.LEARNING, TaskStatus.State.PROCESSING, false)),
                first.items());
        assertTrue(first.hasMore());
        assertEquals(List.of(
                new AnalysisScopeDirectory.Entry("complete", AnalysisMode.REVIEW, TaskStatus.State.COMPLETED, true),
                new AnalysisScopeDirectory.Entry(alias, AnalysisMode.GENERAL, TaskStatus.State.COMPLETED, true)),
                second.items());
        assertFalse(second.hasMore());
        assertNull(checkpointService.loadResult(id, "goal", AnalysisMode.REVIEW));
        assertEquals(alias, checkpointService.loadResult(id, alias, AnalysisMode.GENERAL).goal());
    }

    @Test
    void expiredUnclaimedRevisionKeepsItsOldResultUntilTheLegacyScopeIsSuppressed() throws Exception {
        Long id = fixture();
        saveWork(id, "修订目标", AnalysisMode.REVIEW, TaskStage.DISPATCH_PENDING, false, false, 900);
        saveResult(id, "goal:" + AnalysisTaskKeys.legacyGoalDigest("修订目标", AnalysisMode.REVIEW) + ":result", "修订目标");
        String newer = "goal:" + AnalysisTaskKeys.legacyGoalDigest("新成果", AnalysisMode.GENERAL) + ":result";
        saveResult(id, newer, "新成果");
        jdbc.update("UPDATE agent_checkpoints SET updated_at = '2026-11-23 00:00:00.000' " +
                "WHERE media_id = ? AND checkpoint_key = ?", id, newer);
        AnalysisScopeDirectory directory = directory();
        var recent = new AnalysisScopeDirectory.Entry("新成果", AnalysisMode.GENERAL, TaskStatus.State.COMPLETED, true);

        assertEquals(List.of(recent,
                        new AnalysisScopeDirectory.Entry("修订目标", AnalysisMode.REVIEW, TaskStatus.State.COMPLETED, true)),
                directory.list(id, 1, 10).items());
        checkpointService.suppressLegacyResult(id, "修订目标", AnalysisMode.REVIEW);
        assertEquals(List.of(recent,
                        new AnalysisScopeDirectory.Entry("修订目标", AnalysisMode.REVIEW, TaskStatus.State.FAILED, false)),
                directory.list(id, 1, 10).items());
    }

    private Long fixture() {
        MediaFile row = new MediaFile();
        row.setUserId(9000006L);
        row.setFilename("s6-directory-fixture.mp4");
        row.setStatus("COMPLETED");
        row.setFilePath("test://s6-directory");
        row.setUploadTime(LocalDateTime.now());
        assertEquals(1, media.insert(row));
        fixtures.add(row.getId());
        return row.getId();
    }

    private void saveWork(Long id, String goal, AnalysisMode mode, TaskStage stage,
                          boolean claimed, boolean beforeDeadline, long ageMs) throws Exception {
        var work = new AnalysisWorkService.Work();
        work.goal = goal;
        work.mode = mode;
        work.stage = stage;
        work.claimed = claimed;
        work.action = AnalysisTaskMsg.REVISE_ANALYSIS;
        work.firstClaimUntil = clock.millis() + (beforeDeadline ? 1 : -1);
        work.recoverUntil = clock.millis() + (beforeDeadline ? 1 : -1);
        work.leaseUntil = claimed && beforeDeadline ? clock.millis() + 1 : 0;
        work.updatedAt = clock.millis() - ageMs;
        checkpoints.upsert(id, AnalysisWorkService.key(goal, mode), stage.name(), json.writeValueAsString(work));
    }

    private void saveResult(Long id, String key, String goal) throws Exception {
        var result = new AnalysisResult("目录夹具", List.of(), List.of(), List.of(), List.of());
        var state = new AgentState(goal, null, result, null, 1);
        checkpoints.upsert(id, key, TaskStage.ANALYSIS_COMPLETED.name(), json.writeValueAsString(state));
        jdbc.update("UPDATE agent_checkpoints SET updated_at = '2026-11-22 00:00:00.000' " +
                "WHERE media_id = ? AND checkpoint_key = ?", id, key);
    }

    private AnalysisScopeDirectory directory() {
        return new AnalysisScopeDirectory(directoryMapper,
                new AnalysisWorkService(media, checkpoints, json, transactions, clock), lifecycle);
    }
}
