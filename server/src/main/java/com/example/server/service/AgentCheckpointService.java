package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.dto.AgentFeedback;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.TaskStage;
import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.mapper.AgentCheckpointMapper.ResultPayload;
import com.example.server.repository.AgentCheckpointRepository;
import com.example.server.utils.AnalysisTaskKeys.Scope;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.example.server.utils.AnalysisTaskKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 对外只暴露 Agent 领域里的计划、上下文、Critic 和结果 Checkpoint。
 *
 * 目标级 Checkpoint 按媒体、规范目标及实际模式隔离。上下文、分块和反馈仍按媒体保存。
 */
@Service
public class AgentCheckpointService {

    private static final Logger log = LoggerFactory.getLogger(AgentCheckpointService.class);
    private static final int MAX_FEEDBACK_SAMPLES = 200;
    private static final Duration FEEDBACK_TTL = Duration.ofDays(30);

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final AgentCheckpointRepository checkpointRepository;
    private final MediaLifecycleService lifecycle;
    private final AnalysisWorkService analysisWork;

    /** Spring 构造器。分析过程写入通过 AnalysisWorkService 核对受理代次。 */
    @org.springframework.beans.factory.annotation.Autowired
    public AgentCheckpointService(StringRedisTemplate redisTemplate,
                                  ObjectMapper objectMapper,
                                  AgentCheckpointRepository checkpointRepository,
                                  MediaLifecycleService lifecycle,
                                  AnalysisWorkService analysisWork) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.checkpointRepository = checkpointRepository;
        this.lifecycle = lifecycle;
        this.analysisWork = analysisWork;
    }

    /** 保留测试和历史装配方的构造器。执行上下文重载在此路径上退回普通媒体校验。 */
    public AgentCheckpointService(StringRedisTemplate redisTemplate,
                                  ObjectMapper objectMapper,
                                  AgentCheckpointRepository checkpointRepository,
                                  MediaLifecycleService lifecycle) {
        this(redisTemplate, objectMapper, checkpointRepository, lifecycle, null);
    }

    public VideoContext loadContext(Long mediaId) {
        return checkpointRepository.read(mediaId, mediaCheckpoint("context"), checkpointKey(mediaId),
                "context", VideoContext.class);
    }

    public AgentState loadResult(Long mediaId, String goal) {
        return loadResult(mediaId, goal, AnalysisMode.GENERAL);
    }

    public AgentState loadResult(Long mediaId, String goal, AnalysisMode mode) {
        Scope scope = AnalysisTaskKeys.scope(mediaId, goal, mode);
        String currentKey = goalCheckpoint(scope.goal(), scope.mode(), "result");
        String legacyKey = "goal:" + AnalysisTaskKeys.legacyGoalDigest(scope.goal(), scope.mode()) + ":result";
        String suppressedKey = suppressedResultKey(scope);
        List<ResultPayload> rows = checkpointRepository.readScopedResult(mediaId, currentKey, legacyKey, suppressedKey);
        for (ResultPayload row : rows) {
            if (currentKey.equals(row.checkpointKey())) return parseResult(scope, row, false);
        }
        if (rows.stream().anyMatch(row -> suppressedKey.equals(row.checkpointKey()))) return null;
        return rows.stream()
                .filter(row -> legacyKey.equals(row.checkpointKey()))
                .findFirst().map(row -> parseResult(scope, row, true)).orElse(null);
    }

    public void suppressLegacyResult(Long mediaId, String goal, AnalysisMode mode) {
        Scope scope = AnalysisTaskKeys.scope(mediaId, goal, mode);
        checkpointRepository.suppressLegacyResult(mediaId, suppressedResultKey(scope));
    }

    private AgentState parseResult(Scope scope, ResultPayload row, boolean legacy) {
        if (row.payload() == null) return null;
        try {
            AgentState state = objectMapper.readValue(row.payload(), AgentState.class);
            if (state == null || state.result() == null) return null;
            if (legacy) {
                return scope.equals(proveLegacyScope(scope.mediaId(), row.checkpointKey(), state.goal())) ? state : null;
            }
            return scope.goal().equals(state.goal()) ? state : null;
        } catch (JsonProcessingException e) {
            log.warn("analysis_result_payload_invalid mediaId={} checkpoint={}", scope.mediaId(), row.checkpointKey());
            return null;
        }
    }

    private Scope proveLegacyScope(Long mediaId, String checkpointKey, String payloadGoal) {
        if (payloadGoal == null || payloadGoal.trim().isBlank()) return null;
        AnalysisMode matchedMode = null;
        for (AnalysisMode candidateMode : AnalysisMode.values()) {
            String possibleKey = "goal:" + AnalysisTaskKeys.legacyGoalDigest(payloadGoal, candidateMode) + ":result";
            if (!possibleKey.equals(checkpointKey)) continue;
            if (matchedMode != null) return null;
            matchedMode = candidateMode;
        }
        if (matchedMode == null) {
            log.warn("analysis_legacy_scope_unverified mediaId={} checkpoint={}", mediaId, checkpointKey);
            return null;
        }
        return AnalysisTaskKeys.scope(mediaId, payloadGoal, matchedMode);
    }

    private String suppressedResultKey(Scope scope) {
        return "legacy-suppressed:" + scope.namespace();
    }

    public AgentState.AgentPlan loadPlan(Long mediaId, String goal) {
        return loadPlan(mediaId, goal, AnalysisMode.GENERAL);
    }

    @Transactional(readOnly = true)
    public AgentState.AgentPlan loadPlan(Long mediaId, String goal, AnalysisMode mode) {
        if (analysisWork != null) {
            var work = analysisWork.current(mediaId, goal, mode);
            if (work != null) {
                var plan = readProcess(mediaId, goal, mode, work, "plan", AgentState.AgentPlan.class);
                if (plan != null) return plan;
                if (work.revisionApplied) {
                    var revision = checkpointRepository.readUncached(
                            mediaId, revisionCheckpoint(goal, mode), RevisionCheckpoint.class);
                    if (revision != null && revision.applied()) return revision.plan();
                }
            }
            var saved = loadResult(mediaId, goal, mode);
            return saved == null ? null : saved.plan();
        }
        return checkpointRepository.read(mediaId, goalCheckpoint(goal, mode, "plan"), goalKey(mediaId, goal, mode),
                "plan", AgentState.AgentPlan.class);
    }

    public AgentState.AgentPlan loadPlan(FixedMaterialStore.Execution execution, String goal, AnalysisMode mode) {
        return analysisWork.withInput(execution, goal, mode, work -> {
            AgentState.AgentPlan plan = readProcess(execution.mediaId(), goal, mode, work, "plan", AgentState.AgentPlan.class);
            if (plan == null && work.revisionApplied) {
                var revision = checkpointRepository.readLocked(execution.mediaId(),
                        revisionCheckpoint(goal, mode), RevisionCheckpoint.class);
                if (revision != null && revision.applied()) return revision.plan();
            }
            return plan;
        });
    }

    public AgentState loadCriticState(Long mediaId, String goal) {
        return loadCriticState(mediaId, goal, AnalysisMode.GENERAL);
    }

    @Transactional(readOnly = true)
    public AgentState loadCriticState(Long mediaId, String goal, AnalysisMode mode) {
        if (analysisWork != null) {
            var work = analysisWork.current(mediaId, goal, mode);
            return work == null ? null : readProcess(mediaId, goal, mode, work, "criticState", AgentState.class);
        }
        return checkpointRepository.read(mediaId, goalCheckpoint(goal, mode, "criticState"), goalKey(mediaId, goal, mode),
                "criticState", AgentState.class);
    }

    public AgentState loadCriticState(FixedMaterialStore.Execution execution, String goal, AnalysisMode mode) {
        return analysisWork.withInput(execution, goal, mode,
                work -> readProcess(execution.mediaId(), goal, mode, work, "criticState", AgentState.class));
    }

    public TaskStage loadStage(Long mediaId, String goal) {
        return loadStage(mediaId, goal, AnalysisMode.GENERAL);
    }

    public TaskStage loadStage(Long mediaId, String goal, AnalysisMode mode) {
        return checkpointRepository.readStage(
                mediaId, goalCheckpoint(goal, mode, "stage"), goalKey(mediaId, goal, mode));
    }

    public void saveStage(Long mediaId, String goal, TaskStage stage) {
        saveStage(mediaId, goal, AnalysisMode.GENERAL, stage);
    }

    public void saveStage(Long mediaId, String goal, AnalysisMode mode, TaskStage stage) {
        String key = goalKey(mediaId, goal, mode);
        checkpointRepository.writeStage(mediaId, goalCheckpoint(goal, mode, "stage"), key, stage);
        rememberGoalKey(mediaId, key);
    }

    /** 只允许当前分析执行代次推进目标阶段。 */
    public void saveStage(FixedMaterialStore.Execution execution, String goal,
                          AnalysisMode mode, TaskStage stage) {
        guarded(execution, () -> saveStage(execution.mediaId(), goal, mode, stage));
    }

    public List<VideoChunk> loadChunks(Long mediaId) {
        return checkpointRepository.read(
                mediaId,
                mediaCheckpoint("chunks"),
                checkpointKey(mediaId),
                "chunks",
                new TypeReference<List<VideoChunk>>() { });
    }

    public void saveContext(Long mediaId, VideoContext context) {
        VideoContext reusableContext = context.withGoal("");
        checkpointRepository.write(mediaId, mediaCheckpoint("context"), mediaCheckpoint("stage"),
                checkpointKey(mediaId), "context", TaskStage.CONTEXT_COMPLETED, reusableContext);
    }

    /** 固定材料生成完成后的 context 投影也必须绑定当前分析执行代次。 */
    public void saveContext(FixedMaterialStore.Execution execution, VideoContext context) {
        guarded(execution, () -> saveContext(execution.mediaId(), context));
    }

    public void saveChunks(Long mediaId, List<VideoChunk> chunks) {
        checkpointRepository.write(mediaId, mediaCheckpoint("chunks"), mediaCheckpoint("stage"),
                checkpointKey(mediaId), "chunks", TaskStage.CHUNKS_COMPLETED, List.copyOf(chunks));
    }

    public void saveResult(Long mediaId, AgentState state) {
        saveResult(mediaId, state, AnalysisMode.GENERAL);
    }

    public void saveResult(Long mediaId, AgentState state, AnalysisMode mode) {
        TaskStage stage = state.critique() != null && state.critique().passed()
                ? TaskStage.ANALYSIS_COMPLETED : TaskStage.ANALYSIS_COMPLETED_WITH_WARNINGS;
        String key = goalKey(mediaId, state.goal(), mode);
        checkpointRepository.write(mediaId, goalCheckpoint(state.goal(), mode, "result"),
                goalCheckpoint(state.goal(), mode, "stage"),
                key, "result", stage, state);
        rememberGoalKey(mediaId, key);
    }

    /** 结果写入的执行代次适配。完成标记由 AnalysisWorkService 在外层提交。 */
    public void saveResult(FixedMaterialStore.Execution execution, AgentState state,
                           AnalysisMode mode) {
        analysisWork.withInput(execution, state.goal(), mode, work -> {
            saveResult(execution.mediaId(), state, mode);
            if (work.revisionApplied) completeStagedRevision(execution.mediaId(), state.goal(), mode);
            return null;
        });
    }

    public void savePlan(Long mediaId, String goal, AgentState.AgentPlan plan) {
        savePlan(mediaId, goal, AnalysisMode.GENERAL, plan);
    }

    public void savePlan(Long mediaId, String goal, AnalysisMode mode, AgentState.AgentPlan plan) {
        String key = goalKey(mediaId, goal, mode);
        checkpointRepository.write(mediaId, goalCheckpoint(goal, mode, "plan"), goalCheckpoint(goal, mode, "stage"),
                key, "plan", TaskStage.PLAN_COMPLETED, plan);
        rememberGoalKey(mediaId, key);
    }

    public void savePlan(FixedMaterialStore.Execution execution, String goal,
                         AnalysisMode mode, AgentState.AgentPlan plan) {
        writeProcess(execution, goal, mode, "plan", TaskStage.PLAN_COMPLETED, plan);
    }

    public void saveCriticState(Long mediaId, AgentState state) {
        saveCriticState(mediaId, state, AnalysisMode.GENERAL);
    }

    public void saveCriticState(Long mediaId, AgentState state, AnalysisMode mode) {
        TaskStage stage = state.critique() != null && state.critique().passed()
                ? TaskStage.CRITIC_PASSED : TaskStage.CRITIC_RETRY_REQUIRED;
        String key = goalKey(mediaId, state.goal(), mode);
        checkpointRepository.write(mediaId, goalCheckpoint(state.goal(), mode, "criticState"),
                goalCheckpoint(state.goal(), mode, "stage"),
                key, "criticState", stage, state);
        rememberGoalKey(mediaId, key);
    }

    public void saveCriticState(FixedMaterialStore.Execution execution, AgentState state,
                                AnalysisMode mode) {
        TaskStage stage = state.critique() != null && state.critique().passed()
                ? TaskStage.CRITIC_PASSED : TaskStage.CRITIC_RETRY_REQUIRED;
        writeProcess(execution, state.goal(), mode, "criticState", stage, state);
    }

    public void saveExecutionState(Long mediaId, AgentState state) {
        saveExecutionState(mediaId, state, AnalysisMode.GENERAL);
    }

    public void saveExecutionState(Long mediaId, AgentState state, AnalysisMode mode) {
        String key = goalKey(mediaId, state.goal(), mode);
        checkpointRepository.write(mediaId,
                goalCheckpoint(state.goal(), mode, "criticState"),
                goalCheckpoint(state.goal(), mode, "stage"),
                key, "criticState", TaskStage.EXECUTOR_COMPLETED, state);
        rememberGoalKey(mediaId, key);
    }

    public void saveExecutionState(FixedMaterialStore.Execution execution, AgentState state,
                                   AnalysisMode mode) {
        writeProcess(execution, state.goal(), mode, "criticState", TaskStage.EXECUTOR_COMPLETED, state);
    }

    private void writeProcess(FixedMaterialStore.Execution execution, String goal, AnalysisMode mode,
                              String phase, TaskStage stage, Object value) {
        analysisWork.withInput(execution, goal, mode, work -> {
            var snapshot = new ProcessSnapshot(execution.admissionId(), execution.executionId(),
                    work.inputFingerprint, objectMapper.valueToTree(value));
            checkpointRepository.writeUncached(execution.mediaId(), processKey(goal, mode, phase), stage, snapshot);
            return null;
        });
    }

    private <T> T readProcess(Long mediaId, String goal, AnalysisMode mode, AnalysisWorkService.Work work,
                              String phase, Class<T> type) {
        var snapshot = checkpointRepository.readUncached(mediaId, processKey(goal, mode, phase),
                ProcessSnapshot.class);
        if (snapshot == null || work.inputFingerprint == null || !work.inputFingerprint.equals(snapshot.inputFingerprint())
                || (!work.admissionId.equals(snapshot.admissionId())
                    && !java.util.Objects.equals(work.processOriginAdmissionId, snapshot.admissionId()))) return null;
        return objectMapper.convertValue(snapshot.value(), type);
    }

    private String processKey(String goal, AnalysisMode mode, String phase) {
        return "process:" + AnalysisTaskKeys.goalDigest(goal, mode) + ":" + phase;
    }

    public void stageRevision(Long mediaId, String goal, AgentState.AgentPlan plan) {
        stageRevision(mediaId, goal, AnalysisMode.GENERAL, plan);
    }

    public void stageRevision(Long mediaId, String goal, AnalysisMode mode, AgentState.AgentPlan plan) {
        String key = revisionKey(mediaId, goal, mode);
        checkpointRepository.writeStandalone(
                mediaId,
                revisionCheckpoint(goal, mode),
                key,
                "revision",
                TaskStage.REVISION_PENDING,
                new RevisionCheckpoint(plan, false));
        rememberGoalKey(mediaId, key);
    }

    @Transactional
    public boolean beginStagedRevision(Long mediaId, String goal) {
        return beginStagedRevision(mediaId, goal, AnalysisMode.GENERAL);
    }

    public boolean isRevisionPending(Long mediaId, String goal, AnalysisMode mode) {
        RevisionCheckpoint revision = checkpointRepository.read(mediaId, revisionCheckpoint(goal, mode),
                revisionKey(mediaId, goal, mode), "revision", RevisionCheckpoint.class);
        return revision != null && !revision.applied();
    }

    @Transactional
    public boolean beginStagedRevision(Long mediaId, String goal, AnalysisMode mode) {
        String key = revisionKey(mediaId, goal, mode);
        RevisionCheckpoint revision = checkpointRepository.readLocked(
                mediaId, revisionCheckpoint(goal, mode), RevisionCheckpoint.class);
        if (revision == null) return false;
        if (revision.applied()) return true;

        checkpointRepository.deleteByPrefix(mediaId, goalCheckpoint(goal, mode, ""));
        afterCommit(() -> {
            try {
                redisTemplate.delete(goalKey(mediaId, goal, mode));
            } catch (RuntimeException e) {
                log.warn("agent_revision_cache_reset_failed mediaId={}", mediaId, e);
            }
        });
        if (revision.plan() != null) savePlan(mediaId, goal, mode, revision.plan());
        checkpointRepository.writeStandalone(
                mediaId,
                revisionCheckpoint(goal, mode),
                key,
                "revision",
                TaskStage.REVISION_APPLIED,
                new RevisionCheckpoint(revision.plan(), true));
        return true;
    }

    public void completeStagedRevision(Long mediaId, String goal, AnalysisMode mode) {
        checkpointRepository.delete(
                mediaId, revisionCheckpoint(goal, mode), revisionKey(mediaId, goal, mode));
    }

    public void cancelStagedRevision(Long mediaId, String goal) {
        cancelStagedRevision(mediaId, goal, AnalysisMode.GENERAL);
    }

    public void cancelStagedRevision(Long mediaId, String goal, AnalysisMode mode) {
        checkpointRepository.delete(
                mediaId, revisionCheckpoint(goal, mode), revisionKey(mediaId, goal, mode));
    }

    public void saveFeedback(AgentFeedback feedback) {
        try {
            String payload = objectMapper.writeValueAsString(feedback.normalized());
            afterCommit(() -> lifecycle.writeRuntimeProjection(feedback.mediaId(), () -> {
                redisTemplate.opsForList().rightPush(feedbackKey(feedback.mediaId()), payload);
                redisTemplate.opsForList().trim(feedbackKey(feedback.mediaId()), -MAX_FEEDBACK_SAMPLES, -1);
                redisTemplate.expire(feedbackKey(feedback.mediaId()), FEEDBACK_TTL);
            }));
        } catch (Exception e) {
            throw new IllegalStateException("保存 Agent 用户反馈失败", e);
        }
    }

    public List<AgentFeedback> loadFeedback(Long mediaId) {
        lifecycle.requireActive(mediaId);
        List<String> values = redisTemplate.opsForList().range(feedbackKey(mediaId), 0, -1);
        if (values == null) return List.of();
        return values.stream().map(value -> {
            try {
                return objectMapper.readValue(value, AgentFeedback.class);
            } catch (Exception e) {
                log.warn("agent_feedback_deserialize_failed mediaId={}", mediaId, e);
                return null;
            }
        }).filter(java.util.Objects::nonNull).toList();
    }

    public void saveFailure(Long mediaId, String goal, TaskStage failedStage, Exception error) {
        saveFailure(mediaId, goal, AnalysisMode.GENERAL, failedStage, error);
    }

    public void saveFailure(Long mediaId, String goal, AnalysisMode mode, TaskStage failedStage, Exception error) {
        String key = goalKey(mediaId, goal, mode);
        checkpointRepository.writeStage(
                mediaId, goalCheckpoint(goal, mode, "stage"), key, TaskStage.FAILED);
        afterCommit(() -> lifecycle.writeRuntimeProjection(mediaId, () -> {
            redisTemplate.opsForHash().put(key, "failedStage", failedStage.name());
            redisTemplate.opsForHash().put(key, "errorType", error.getClass().getSimpleName());
            redisTemplate.expire(key, Duration.ofDays(7));
        }));
        rememberGoalKey(mediaId, key);
    }

    public void deleteMedia(Long mediaId) {
        checkpointRepository.deleteByMediaId(mediaId);
        try {
            Set<String> goalKeys = redisTemplate.opsForSet().members(goalIndexKey(mediaId));
            List<String> keys = new ArrayList<>();
            keys.add(checkpointKey(mediaId));
            keys.add(feedbackKey(mediaId));
            keys.add(goalIndexKey(mediaId));
            if (goalKeys != null) keys.addAll(goalKeys);
            redisTemplate.delete(keys);
        } catch (RuntimeException e) {
            log.warn("agent_checkpoint_cache_cleanup_failed mediaId={}", mediaId, e);
        }
    }

    private void rememberGoalKey(Long mediaId, String key) {
        afterCommit(() -> rememberGoalKeyNow(mediaId, key));
    }

    private void rememberGoalKeyNow(Long mediaId, String key) {
        try {
            lifecycle.writeRuntimeProjection(mediaId, () -> {
                redisTemplate.opsForSet().add(goalIndexKey(mediaId), key);
                redisTemplate.expire(goalIndexKey(mediaId), Duration.ofDays(7));
            });
        } catch (RuntimeException e) {
            log.warn("agent_checkpoint_index_write_failed mediaId={} key={}", mediaId, key, e);
        }
    }

    private void afterCommit(Runnable action) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() { action.run(); }
        });
    }

    private String checkpointKey(Long mediaId) {
        return "agent:checkpoint:" + mediaId;
    }

    private String goalKey(Long mediaId, String goal, AnalysisMode mode) {
        return checkpointKey(mediaId) + ":goal:" + AnalysisTaskKeys.goalDigest(goal, mode);
    }

    private String feedbackKey(Long mediaId) {
        return "agent:feedback:" + mediaId;
    }

    private String revisionKey(Long mediaId, String goal, AnalysisMode mode) {
        return goalKey(mediaId, goal, mode) + ":revision";
    }

    private String revisionCheckpoint(String goal, AnalysisMode mode) {
        return "revision:" + AnalysisTaskKeys.goalDigest(goal, mode);
    }

    private String goalIndexKey(Long mediaId) {
        return checkpointKey(mediaId) + ":goals";
    }

    private String mediaCheckpoint(String field) {
        return "media:" + field;
    }

    private void guarded(FixedMaterialStore.Execution execution, Runnable write) {
        if (execution == null) {
            throw new IllegalArgumentException("analysis execution is required");
        }
        if (analysisWork == null) {
            write.run();
            return;
        }
        analysisWork.guard(execution, write);
    }

    private String goalCheckpoint(String goal, AnalysisMode mode, String field) {
        return "goal:" + AnalysisTaskKeys.goalDigest(goal, mode) + ":" + field;
    }

    private record RevisionCheckpoint(AgentState.AgentPlan plan, boolean applied) {
    }

    private record ProcessSnapshot(String admissionId, String executionId, String inputFingerprint, JsonNode value) {
    }
}
