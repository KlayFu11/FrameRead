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

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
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
    private static final String FEEDBACK_KEY_PREFIX = "agent:feedback:";
    private static final String CURRENT_FEEDBACK_KEY_PREFIX = "agent:feedback:v2:";

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final AgentCheckpointRepository checkpointRepository;
    private final MediaLifecycleService lifecycle;
    private final AnalysisWorkService analysisWork;
    private final Clock clock;

    /** Spring 构造器。分析过程写入通过 AnalysisWorkService 核对受理代次。 */
    @org.springframework.beans.factory.annotation.Autowired
    public AgentCheckpointService(StringRedisTemplate redisTemplate,
                                  ObjectMapper objectMapper,
                                  AgentCheckpointRepository checkpointRepository,
                                  MediaLifecycleService lifecycle,
                                  AnalysisWorkService analysisWork) {
        this(redisTemplate, objectMapper, checkpointRepository, lifecycle, analysisWork,
                Clock.systemUTC());
    }

    AgentCheckpointService(StringRedisTemplate redisTemplate,
                           ObjectMapper objectMapper,
                           AgentCheckpointRepository checkpointRepository,
                           MediaLifecycleService lifecycle,
                           AnalysisWorkService analysisWork,
                           Clock clock) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.checkpointRepository = checkpointRepository;
        this.lifecycle = lifecycle;
        this.analysisWork = analysisWork;
        this.clock = clock;
    }

    /** 保留测试和历史装配方的构造器。执行上下文重载在此路径上退回普通媒体校验。 */
    public AgentCheckpointService(StringRedisTemplate redisTemplate,
                                  ObjectMapper objectMapper,
                                  AgentCheckpointRepository checkpointRepository,
                                  MediaLifecycleService lifecycle) {
        this(redisTemplate, objectMapper, checkpointRepository, lifecycle, null, Clock.systemUTC());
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

    /** 在同一读取快照内取得已提交报告及其完成身份，避免并发完成时报告与身份一新一旧。 */
    @Transactional(readOnly = true)
    public ReportView loadReportView(Long mediaId, String goal, AnalysisMode mode) {
        AgentState report = loadResult(mediaId, goal, mode);
        String completionId = analysisWork == null ? null : analysisWork.reportCompletionId(mediaId, goal, mode);
        return new ReportView(report, completionId);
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
        analysisWork.writeProcessStage(execution, goal, mode, phase, work -> {
            var snapshot = new ProcessSnapshot(execution.admissionId(), execution.executionId(),
                    work.inputFingerprint, objectMapper.valueToTree(value));
            checkpointRepository.writeUncached(execution.mediaId(), processKey(goal, mode, phase), stage, snapshot);
        });
    }

    private <T> T readProcess(Long mediaId, String goal, AnalysisMode mode, AnalysisWorkService.Work work,
                              String phase, Class<T> type) {
        var snapshot = checkpointRepository.readUncached(mediaId, processKey(goal, mode, phase),
                ProcessSnapshot.class);
        if (snapshot == null || work.inputFingerprint == null || !work.inputFingerprint.equals(snapshot.inputFingerprint())) {
            return null;
        }
        // 重放受理按阶段保存可继承的写入者引用；旧记录没有引用时沿用受理/原受理核对。
        if (work.stageRefs != null && work.stageRefs.containsKey(phase)) {
            var ref = work.stageRefs.get(phase);
            return ref.admissionId().equals(snapshot.admissionId())
                    && ref.executionId().equals(snapshot.executionId())
                    ? objectMapper.convertValue(snapshot.value(), type) : null;
        }
        if (!work.admissionId.equals(snapshot.admissionId())
                && !java.util.Objects.equals(work.processOriginAdmissionId, snapshot.admissionId())) return null;
        return objectMapper.convertValue(snapshot.value(), type);
    }

    private String processKey(String goal, AnalysisMode mode, String phase) {
        return "process:" + AnalysisTaskKeys.goalDigest(goal, mode) + ":" + phase;
    }

    public void stageRevision(Long mediaId, String goal, AgentState.AgentPlan plan) {
        stageRevision(mediaId, goal, AnalysisMode.GENERAL, plan);
    }

    public void stageRevision(Long mediaId, String goal, AnalysisMode mode, AgentState.AgentPlan plan) {
        stageRevision(mediaId, goal, mode, plan, null, goal, mode);
    }

    /** 在受理事务内暂存修订，并把原作用域、有效修订作用域和计划一起绑定到受理。 */
    public void stageRevision(Long mediaId, String goal, AnalysisMode mode, AgentState.AgentPlan plan,
                              String admissionId, String originalGoal, AnalysisMode originalMode) {
        String key = revisionKey(mediaId, goal, mode);
        checkpointRepository.writeStandalone(
                mediaId,
                revisionCheckpoint(goal, mode),
                key,
                "revision",
                TaskStage.REVISION_PENDING,
                new RevisionCheckpoint(admissionId, originalGoal,
                        originalMode == null ? null : originalMode.name(), plan, false));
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
        return beginStagedRevision(mediaId, goal, mode, null, null);
    }

    /**
     * 按领取的受理应用修订。待应用的修订必须属于当前受理或可证明的原受理；
     * 已应用修订在重投时直接继承，不再次重置。
     */
    @Transactional
    public boolean beginStagedRevision(Long mediaId, String goal, AnalysisMode mode,
                                       String admissionId, String originAdmissionId) {
        String key = revisionKey(mediaId, goal, mode);
        RevisionCheckpoint revision = checkpointRepository.readLocked(
                mediaId, revisionCheckpoint(goal, mode), RevisionCheckpoint.class);
        if (revision == null) return false;
        if (revision.applied()) return true;
        if (revision.admissionId() != null && admissionId != null
                && !revision.admissionId().equals(admissionId)
                && !revision.admissionId().equals(originAdmissionId)) {
            log.warn("agent_revision_admission_mismatch mediaId={} admissionId={} revisionAdmission={} "
                            + "originalGoal={} originalMode={}",
                    mediaId, admissionId, revision.admissionId(), revision.originalGoal(), revision.originalMode());
            return false;
        }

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
                new RevisionCheckpoint(revision.admissionId(), revision.originalGoal(),
                        revision.originalMode(), revision.plan(), true));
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

    /** 普通反馈以 Redis 实际写入为成功条件，写入时间由服务器确定。 */
    public void saveFeedback(AgentFeedback feedback) {
        AgentFeedback recorded = feedback.recordedAt(Instant.ofEpochMilli(clock.millis()));
        String payload;
        try {
            payload = objectMapper.writeValueAsString(recorded);
        } catch (Exception error) {
            throw new IllegalStateException("保存 Agent 用户反馈失败", error);
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            // 修订受理事务内只登记投影：提交后再写，避免嵌套媒体行锁；失败保留诊断不撤销受理。
            afterCommit(() -> {
                try {
                    writeFeedback(recorded, payload, false);
                } catch (RuntimeException error) {
                    log.warn("agent_feedback_projection_failed mediaId={}", recorded.mediaId(), error);
                }
            });
            return;
        }
        writeFeedback(recorded, payload, true);
    }

    private void writeFeedback(AgentFeedback recorded, String payload, boolean requireConfirmation) {
        boolean written;
        try {
            written = lifecycle.tryWriteRuntimeProjection(recorded.mediaId(), () -> {
                var zset = redisTemplate.opsForZSet();
                zset.add(currentFeedbackKey(recorded.mediaId()), payload, recorded.createdAt().toEpochMilli());
                zset.removeRangeByScore(currentFeedbackKey(recorded.mediaId()), 0,
                        Math.nextDown(feedbackExpiryBoundary()));
                zset.removeRange(currentFeedbackKey(recorded.mediaId()), 0,
                        -(MAX_FEEDBACK_SAMPLES + 1));
                redisTemplate.expire(currentFeedbackKey(recorded.mediaId()), FEEDBACK_TTL);
            });
        } catch (RuntimeException error) {
            log.warn("agent_feedback_write_failed mediaId={}", recorded.mediaId(), error);
            throw new com.example.server.exception.BusinessException(
                    com.example.server.common.ErrorCode.SERVICE_UNAVAILABLE,
                    "反馈暂时无法保存，请稍后再试", "FEEDBACK_UNSAVED");
        }
        if (!written && requireConfirmation) {
            throw new com.example.server.exception.BusinessException(
                    com.example.server.common.ErrorCode.NOT_FOUND, "媒体已删除或不可用");
        }
    }

    /** 修订反馈只是投影：写入失败保留诊断，不撤销已提交的受理与计划事实。 */
    public void saveRevisionFeedback(AgentFeedback feedback) {
        saveFeedback(feedback);
    }

    /**
     * 合并读取存量与新版反馈：逐条按写入时间剔除过期记录，再共用每媒体 200 条上限。
     * 存量记录按合法 {@code createdAt} 回读，回读期限取 createdAt 后 30 天与原键到期的较早者。
     */
    public List<AgentFeedback> loadFeedback(Long mediaId) {
        lifecycle.requireActive(mediaId);
        long now = clock.millis();
        List<AgentFeedback> feedback = new ArrayList<>(readLegacyFeedback(mediaId, now));
        feedback.addAll(readCurrentFeedback(mediaId, now));
        feedback.sort(java.util.Comparator.comparing(AgentFeedback::createdAt));
        return feedback.size() <= MAX_FEEDBACK_SAMPLES
                ? feedback
                : feedback.subList(feedback.size() - MAX_FEEDBACK_SAMPLES, feedback.size());
    }

    private List<AgentFeedback> readLegacyFeedback(Long mediaId, long now) {
        List<String> values = redisTemplate.opsForList().range(feedbackKey(mediaId), 0, -1);
        if (values == null || values.isEmpty()) return List.of();
        // 键仍存在即说明尚未到期，因此逐条期限等于 createdAt 后 30 天。
        long limit = now - FEEDBACK_TTL.toMillis();
        List<AgentFeedback> result = new ArrayList<>();
        for (String value : values) {
            AgentFeedback record = parseFeedback(mediaId, value);
            if (record == null || record.createdAt() == null) continue;
            if (record.createdAt().toEpochMilli() < limit) continue;
            result.add(record);
        }
        return result;
    }

    private List<AgentFeedback> readCurrentFeedback(Long mediaId, long now) {
        Set<String> values = redisTemplate.opsForZSet().rangeByScore(
                currentFeedbackKey(mediaId), now - FEEDBACK_TTL.toMillis(), Double.MAX_VALUE);
        if (values == null || values.isEmpty()) return List.of();
        List<AgentFeedback> result = new ArrayList<>();
        for (String value : values) {
            AgentFeedback record = parseFeedback(mediaId, value);
            if (record != null && record.createdAt() != null) result.add(record);
        }
        return result;
    }

    private AgentFeedback parseFeedback(Long mediaId, String value) {
        try {
            return objectMapper.readValue(value, AgentFeedback.class);
        } catch (Exception error) {
            log.warn("agent_feedback_deserialize_failed mediaId={}", mediaId, error);
            return null;
        }
    }

    private long feedbackExpiryBoundary() {
        return clock.millis() - FEEDBACK_TTL.toMillis();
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
            keys.add(currentFeedbackKey(mediaId));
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
        return FEEDBACK_KEY_PREFIX + mediaId;
    }

    private String currentFeedbackKey(Long mediaId) {
        return CURRENT_FEEDBACK_KEY_PREFIX + mediaId;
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

    private record RevisionCheckpoint(String admissionId, String originalGoal, String originalMode,
                                      AgentState.AgentPlan plan, boolean applied) {
    }

    /** @param report 已提交报告，可为空；@param completionId 与该报告同快照的完成身份 */
    public record ReportView(AgentState report, String completionId) { }

    private record ProcessSnapshot(String admissionId, String executionId, String inputFingerprint, JsonNode value) {
    }
}
