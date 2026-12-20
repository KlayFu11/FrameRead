package com.example.server.service;

import com.example.server.common.ErrorCode;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.dto.TaskStage;
import com.example.server.dto.VideoContext;
import com.example.server.exception.BusinessException;
import com.example.server.mapper.AgentCheckpointMapper;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.utils.AnalysisTaskKeys;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

@Service
public class AnalysisWorkService {
    static final String PREFIX = "work:";
    public static final int PROTOCOL = 2;
    public static final int MAX_ATTEMPTS = 3;
    /** 普通受理在派生准备前持久保存的路径选择。 */
    public static final String ROUTE_LOCAL = "LOCAL";
    public static final String ROUTE_REPORT_REUSE = "REPORT_REUSE";
    private static final long FIRST_CLAIM_MS = Duration.ofMinutes(5).toMillis();
    private static final long RECOVERY_MS = Duration.ofHours(6).toMillis();
    private static final long LEASE_MS = Duration.ofSeconds(120).toMillis();
    private static final String[] INHERITABLE_PHASES = {"plan", "criticState"};

    private final MediaFileMapper media;
    private final AgentCheckpointMapper checkpoints;
    private final ObjectMapper json;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final AnalysisBudgetSettings budget;
    private final FailedAnalysisTaskLedger failures;
    private final AnalysisCallLedger calls;

    @Autowired
    public AnalysisWorkService(MediaFileMapper media, AgentCheckpointMapper checkpoints, ObjectMapper json,
                               PlatformTransactionManager manager, AnalysisBudgetSettings budget,
                               FailedAnalysisTaskLedger failures, AnalysisCallLedger calls,
                               @Value("${frameread.db.timezone:Asia/Shanghai}") String dbTimezone) {
        this(media, checkpoints, json, manager, Clock.system(ZoneId.of(dbTimezone)), budget, failures, calls);
    }

    AnalysisWorkService(MediaFileMapper media, AgentCheckpointMapper checkpoints, ObjectMapper json,
                        PlatformTransactionManager manager) {
        this(media, checkpoints, json, manager, Clock.systemUTC(), null, null, null);
    }

    AnalysisWorkService(MediaFileMapper media, AgentCheckpointMapper checkpoints, ObjectMapper json,
                        PlatformTransactionManager manager, Clock clock) {
        this(media, checkpoints, json, manager, clock, null, null, null);
    }

    AnalysisWorkService(MediaFileMapper media, AgentCheckpointMapper checkpoints, ObjectMapper json,
                        PlatformTransactionManager manager, Clock clock, AnalysisBudgetSettings budget) {
        this(media, checkpoints, json, manager, clock, budget, null, null);
    }

    AnalysisWorkService(MediaFileMapper media, AgentCheckpointMapper checkpoints, ObjectMapper json,
                        PlatformTransactionManager manager, Clock clock, AnalysisBudgetSettings budget,
                        FailedAnalysisTaskLedger failures) {
        this(media, checkpoints, json, manager, clock, budget, failures, null);
    }

    AnalysisWorkService(MediaFileMapper media, AgentCheckpointMapper checkpoints, ObjectMapper json,
                        PlatformTransactionManager manager, Clock clock, AnalysisBudgetSettings budget,
                        FailedAnalysisTaskLedger failures, AnalysisCallLedger calls) {
        this.media = media;
        this.checkpoints = checkpoints;
        this.json = json;
        this.transactions = new TransactionTemplate(manager);
        this.clock = clock;
        this.budget = budget;
        this.failures = failures;
        this.calls = calls;
    }

    public Work current(Long mediaId, String goal, AnalysisMode mode) {
        return load(mediaId, key(goal, mode));
    }

    /** 当前作用域已提交报告的完成身份；从未完成或没有工作记录时为空。 */
    public String reportCompletionId(Long mediaId, String goal, AnalysisMode mode) {
        Work work = load(mediaId, key(goal, mode));
        return work == null ? null : work.completionId;
    }

    public long now() {
        return clock.millis();
    }

    /** 到期扫描与写入共用数据库会话所在的本地时间口径。 */
    public LocalDateTime localNow() {
        return LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(now()), clock.getZone());
    }

    public Admission admit(AnalysisTaskMsg message, Supplier<Boolean> resultApplicable, Runnable onAdmission) {
        return admit(message, resultApplicable, onAdmission, null);
    }

    /**
     * @param expectedReport 非空时在受理事务内复核该作用域仍是客户端所见报告
     */
    public Admission admit(AnalysisTaskMsg message, Supplier<Boolean> resultApplicable, Runnable onAdmission,
                           ExpectedReport expectedReport) {
        AnalysisMode mode = AnalysisMode.fromRequest(message.getMode());
        String key = key(message.getUserGoal(), mode);
        return locked(message.getMediaId(), () -> {
            Work previous = load(message.getMediaId(), key);
            Admission decision = assess(message, previous, resultApplicable);
            if (decision != Admission.CREATED) return decision;
            long now = now();
            // 新受理替换满足终结条件但尚未收敛的旧工作前，先在同一事务内留下失败事实。
            terminalizeIfDue(message.getMediaId(), previous, now);
            requireExpectedReport(message.getMediaId(), expectedReport);
            Work work = new Work();
            work.goal = message.getUserGoal();
            work.mode = mode;
            work.action = message.getAction();
            work.failedTaskId = message.getFailedTaskId();
            work.priorAdmissionId = message.getPriorAdmissionId();
            work.admissionId = UUID.randomUUID().toString();
            work.configVersion = PROTOCOL;
            work.budgetPolicy = budget == null ? null : budget.current();
            work.createdAt = now;
            work.firstClaimUntil = now + FIRST_CLAIM_MS;
            work.recoverUntil = now + RECOVERY_MS;
            work.stage = TaskStage.DISPATCH_PENDING;
            work.version = previous == null ? 0 : previous.version;
            if (previous != null && (message.isRevision() || message.getFailedTaskId() != null)) {
                // 新执行开始前，旧报告仍是该作用域当前可读成果，完成身份保持到下一次完成。
                // 报告资格元数据随完成身份一起保留，修订排队期间旧普通报告仍可作为复用候选；
                // 修订真正应用时再清除资格。
                work.completionSequence = previous.completionSequence;
                work.completionId = previous.completionId;
                work.resultAction = previous.resultAction;
                work.resultFingerprint = previous.resultFingerprint;
                work.resultContentKey = previous.resultContentKey;
                work.resultRuleVersion = previous.resultRuleVersion;
            }
            if (message.isRevision()) {
                work.revisionOriginAdmissionId = work.admissionId;
            }
            if (previous != null && message.getFailedTaskId() != null) {
                work.processOriginAdmissionId = previous.admissionId.equals(message.getPriorAdmissionId())
                        ? previous.admissionId : previous.processOriginAdmissionId;
                work.revisionApplied = previous.revisionApplied;
                if (message.isRevision()) {
                    work.revisionOriginAdmissionId = revisionOrigin(message, previous);
                }
                inheritStageRefs(message, work, previous);
            }
            // 受理 ID 必须在同事务的受理钩子（修订暂存）之前可读，Worker 才能按受理核对修订输入。
            message.setProtocolVersion(PROTOCOL);
            message.setAdmissionId(work.admissionId);
            onAdmission.run();
            save(message.getMediaId(), key, work);
            return Admission.CREATED;
        });
    }

    private void requireExpectedReport(Long mediaId, ExpectedReport expected) {
        if (expected == null) return;
        Work original = load(mediaId, key(expected.goal(), expected.mode()));
        String current = original == null ? null : original.completionId;
        if (!expected.completionId().equals(current)) {
            throw new BusinessException(ErrorCode.CONFLICT, "报告已更新，请刷新后重试", "REPORT_CHANGED");
        }
    }

    public Admission inspect(AnalysisTaskMsg message, Supplier<Boolean> resultApplicable) {
        Long mediaId = message.getMediaId();
        String key = key(message.getUserGoal(), AnalysisMode.fromRequest(message.getMode()));
        return locked(mediaId, () -> assess(message, load(mediaId, key), resultApplicable));
    }

    private Admission assess(AnalysisTaskMsg message, Work previous, Supplier<Boolean> resultApplicable) {
        if (message.getFailedTaskId() != null) {
            boolean sameReplay = previous != null && message.getFailedTaskId().equals(previous.failedTaskId)
                    && Objects.equals(message.getPriorAdmissionId(), previous.priorAdmissionId)
                    && message.getAction().equals(previous.action);
            if (sameReplay) {
                if (previous.stage == TaskStage.COMPLETED) return Admission.CONFIRMED;
                if (previous.stage == TaskStage.DEAD_LETTERED) return Admission.CREATED;
                if (previous.active(now())) {
                    if (previous.claimed || previous.stage == TaskStage.QUEUED) return Admission.CONFIRMED;
                    return Admission.UNKNOWN;
                }
                return Admission.CREATED;
            }
            if (previous == null || !Objects.equals(message.getPriorAdmissionId(), previous.admissionId)
                    || !message.getAction().equals(previous.action) || previous.stage != TaskStage.DEAD_LETTERED) {
                throw new BusinessException(ErrorCode.CONFLICT, "失败任务已被替换或缺少可核实的受理记录");
            }
        }
        if (previous != null && previous.active(now())) {
            return previous.pending() ? Admission.UNKNOWN : Admission.ACTIVE;
        }
        return resultApplicable.get() ? Admission.RESULT : Admission.CREATED;
    }

    public boolean confirm(AnalysisTaskMsg message, boolean brokerConfirmed) {
        return locked(message.getMediaId(), () -> {
            String key = key(message.getUserGoal(), AnalysisMode.fromRequest(message.getMode()));
            Work work = load(message.getMediaId(), key);
            if (!matches(work, message) || !replayBindingValid(message)) return false;
            if (work.claimed) {
                markReplayRequeued(message);
                return true;
            }
            if (now() >= work.firstClaimUntil) return false;
            if (brokerConfirmed && work.pending()) {
                work.stage = TaskStage.QUEUED;
                save(message.getMediaId(), key, work);
            }
            if (brokerConfirmed) markReplayRequeued(message);
            return work.stage == TaskStage.QUEUED;
        });
    }

    public FixedMaterialStore.Execution claim(AnalysisTaskMsg message, Runnable onFirstClaim) {
        String key = key(message.getUserGoal(), AnalysisMode.fromRequest(message.getMode()));
        return locked(message.getMediaId(), () -> {
            Work work = load(message.getMediaId(), key);
            if (!matches(work, message)) throw rejected("EXECUTION_NOT_ADMITTED");
            if (work.stage == TaskStage.COMPLETED || work.stage == TaskStage.DEAD_LETTERED) return null;
            long now = now();
            if (!work.active(now)) throw rejected("EXECUTION_EXPIRED");
            if (work.leaseUntil > now) throw unavailable("EXECUTION_BUSY");
            if (work.attempts >= MAX_ATTEMPTS) throw new AttemptsExhaustedException();
            if (!replayBindingValid(message)) throw rejected("EXECUTION_NOT_ADMITTED");
            if (!work.claimed) onFirstClaim.run();
            work.claimed = true;
            work.executionId = UUID.randomUUID().toString();
            work.attempts++;
            work.leaseUntil = Math.min(work.recoverUntil, now + LEASE_MS);
            work.stage = TaskStage.CONSUMING;
            save(message.getMediaId(), key, work);
            markReplayRequeued(message);
            return new FixedMaterialStore.Execution(message.getMediaId(), key, work.admissionId,
                    work.executionId, work.recoverUntil, work.budgetPolicy);
        });
    }

    public void renew(FixedMaterialStore.Execution execution) {
        locked(execution.mediaId(), () -> {
            Work work = requireLocked(execution);
            work.leaseUntil = Math.min(work.recoverUntil, now() + LEASE_MS);
            persist(execution.mediaId(), execution.scope(), work);
            return null;
        });
    }

    public void guard(FixedMaterialStore.Execution execution, Runnable write) {
        locked(execution.mediaId(), () -> {
            requireLocked(execution);
            write.run();
            return null;
        });
    }

    <T> T withInput(FixedMaterialStore.Execution execution, String goal, AnalysisMode mode, Function<Work, T> action) {
        return locked(execution.mediaId(), () -> {
            Work work = requireLocked(execution);
            if (!work.goal.equals(goal) || work.mode != mode || work.inputFingerprint == null
                    || !work.inputFingerprint.equals(sourceFingerprint(execution.mediaId()))) {
                throw unavailable("EXECUTION_INPUT_MISMATCH");
            }
            return action.apply(work);
        });
    }

    public void bindInput(FixedMaterialStore.Execution execution, String fingerprint) {
        Objects.requireNonNull(fingerprint);
        locked(execution.mediaId(), () -> {
            Work work = requireLocked(execution);
            if (!fingerprint.equals(sourceFingerprint(execution.mediaId()))
                    || (work.inputFingerprint != null && !work.inputFingerprint.equals(fingerprint))) {
                throw unavailable("EXECUTION_INPUT_MISMATCH");
            }
            if (work.inputFingerprint == null) {
                work.inputFingerprint = fingerprint;
                persist(execution.mediaId(), execution.scope(), work);
            }
            return null;
        });
    }

    public Work stage(FixedMaterialStore.Execution execution, TaskStage stage) {
        return locked(execution.mediaId(), () -> {
            Work work = requireLocked(execution);
            work.stage = stage;
            save(execution.mediaId(), execution.scope(), work);
            return work;
        });
    }

    public void complete(FixedMaterialStore.Execution execution, Runnable write) {
        completeWithSummary(execution, () -> {
            write.run();
            return 0;
        });
    }

    public void completeWithSummary(FixedMaterialStore.Execution execution, LongSupplier write) {
        finish(execution, write, true, null);
    }

    /**
     * 普通分析完成时同时记录报告资格：输入指纹、实际动作和规则兼容版本。
     * 只有带资格的事实才能作为跨媒体报告候选。
     */
    public void completeWithSummary(FixedMaterialStore.Execution execution, String ruleVersion,
                                    String contentKey, LongSupplier write) {
        finish(execution, write, true, new ResultQualification(ruleVersion, contentKey));
    }

    void finish(FixedMaterialStore.Execution execution, Runnable write) {
        finish(execution, () -> {
            write.run();
            return 0;
        }, false, null);
    }

    private void finish(FixedMaterialStore.Execution execution, LongSupplier write, boolean verifyInput,
                        ResultQualification qualification) {
        locked(execution.mediaId(), () -> {
            Work work = requireLocked(execution);
            if (verifyInput && (work.inputFingerprint == null
                    || !work.inputFingerprint.equals(sourceFingerprint(execution.mediaId())))) {
                throw unavailable("EXECUTION_INPUT_MISMATCH");
            }
            work.completionSequence = write.getAsLong();
            if (verifyInput) {
                // 每次结果提交形成新的报告完成身份，迟到的追问据此仍归属原报告。
                work.completionId = UUID.randomUUID().toString();
            }
            if (qualification != null) {
                work.resultAction = work.action;
                work.resultFingerprint = work.inputFingerprint;
                work.resultContentKey = qualification.contentKey();
                work.resultRuleVersion = qualification.ruleVersion();
            }
            work.stage = TaskStage.COMPLETED;
            work.leaseUntil = 0;
            save(execution.mediaId(), execution.scope(), work);
            return null;
        });
    }

    /** 当前执行已持久化的路径选择；为空表示尚未决定。 */
    public String route(FixedMaterialStore.Execution execution) {
        return locked(execution.mediaId(), () -> {
            Work work = requireLocked(execution);
            return work.route;
        });
    }

    /**
     * 普通受理在派生准备前持久保存本次路径。同一受理自动重投必须沿用原选择，
     * 不能被新的候选命中改变。报告候选在提交失败后消失时，才允许把 REPORT_REUSE
     * 明确降级为 LOCAL，随后重投沿用本地路径。
     */
    public String markRoute(FixedMaterialStore.Execution execution, String route) {
        Objects.requireNonNull(route, "route");
        return locked(execution.mediaId(), () -> {
            Work work = requireLocked(execution);
            if (work.route == null
                    || (ROUTE_REPORT_REUSE.equals(work.route) && ROUTE_LOCAL.equals(route))) {
                work.route = route;
                persist(execution.mediaId(), execution.scope(), work);
            }
            return work.route;
        });
    }

    public boolean revisionNeedsApply(FixedMaterialStore.Execution execution) {
        return locked(execution.mediaId(), () -> !requireLocked(execution).revisionApplied);
    }

    public void applyRevision(FixedMaterialStore.Execution execution, Runnable reset) {
        applyRevision(execution, work -> reset.run());
    }

    public void applyRevision(FixedMaterialStore.Execution execution, Consumer<Work> reset) {
        locked(execution.mediaId(), () -> {
            Work work = requireLocked(execution);
            if (!work.revisionApplied) {
                reset.accept(work);
                work.revisionApplied = true;
                work.completionSequence = 0;
                // 修订开始重置作用域后，旧普通报告不再具备跨媒体候选资格；报告本身仍可读。
                work.resultAction = null;
                work.resultFingerprint = null;
                work.resultContentKey = null;
                work.resultRuleVersion = null;
                save(execution.mediaId(), execution.scope(), work);
            }
            return null;
        });
    }

    public boolean completed(FixedMaterialStore.Execution execution) {
        Work work = load(execution.mediaId(), execution.scope());
        return work != null && work.stage == TaskStage.COMPLETED
                && execution.admissionId().equals(work.admissionId);
    }

    public Failure fail(FixedMaterialStore.Execution execution, boolean permanent, boolean budget,
                        IntConsumer recordTerminal) {
        return locked(execution.mediaId(), () -> {
            Work work = requireLocked(execution);
            if (budget) {
                work.stage = TaskStage.BUDGET_EXHAUSTED;
                work.terminalReason = "ANALYSIS_BUDGET_EXHAUSTED";
            } else if (permanent || work.attempts >= MAX_ATTEMPTS) {
                recordTerminal.accept(work.attempts);
                work.stage = TaskStage.DEAD_LETTERED;
                work.terminalReason = work.attempts >= MAX_ATTEMPTS
                        ? "ANALYSIS_ATTEMPTS_EXHAUSTED" : null;
            } else {
                work.stage = TaskStage.RETRYING;
            }
            if (work.stage == TaskStage.DEAD_LETTERED || work.stage == TaskStage.BUDGET_EXHAUSTED) {
                markLostCalls(execution.mediaId(), work);
            }
            work.leaseUntil = 0;
            save(execution.mediaId(), execution.scope(), work);
            return new Failure(work.attempts, work.stage == TaskStage.RETRYING);
        });
    }

    /**
     * 第三次尝试结束或恢复期限届满且没有后续投递时，按业务失败路径收敛。
     * 调用方在失败台账写入后再通知；返回空表示当前不满足收敛条件。
     */
    public TerminalConvergence convergeDue(Long mediaId, String key, Consumer<Work> recordTerminal) {
        return locked(mediaId, () -> {
            Work work = load(mediaId, key);
            long now = now();
            String reason = terminalReason(work, now);
            if (reason == null) {
                if (work == null || terminal(work.stage)) checkpoints.clearDue(mediaId, key);
                return null;
            }
            work.stage = TaskStage.DEAD_LETTERED;
            work.leaseUntil = 0;
            work.terminalReason = reason;
            recordTerminal.accept(work);
            markLostCalls(mediaId, work);
            save(mediaId, key, work);
            return new TerminalConvergence(work, reason);
        });
    }

    /** 后续投递只收敛第三/恢复期限已过的受理，不进入业务处理。 */
    public TerminalConvergence convergeExhausted(AnalysisTaskMsg message, Consumer<Work> recordTerminal) {
        return locked(message.getMediaId(), () -> {
            String workKey = key(message.getUserGoal(), AnalysisMode.fromRequest(message.getMode()));
            Work work = load(message.getMediaId(), workKey);
            if (!matches(work, message) || work.stage == TaskStage.COMPLETED
                    || work.stage == TaskStage.DEAD_LETTERED) return null;
            long now = now();
            String reason = terminalReason(work, now);
            if (reason == null) return null;
            work.stage = TaskStage.DEAD_LETTERED;
            work.leaseUntil = 0;
            work.terminalReason = reason;
            recordTerminal.accept(work);
            markLostCalls(message.getMediaId(), work);
            save(message.getMediaId(), workKey, work);
            return new TerminalConvergence(work, reason);
        });
    }

    private void terminalizeIfDue(Long mediaId, Work previous, long now) {
        if (previous == null || failures == null) return;
        String reason = terminalReason(previous, now);
        if (reason == null) return;
        String key = key(previous.goal, previous.mode);
        previous.stage = TaskStage.DEAD_LETTERED;
        previous.leaseUntil = 0;
        previous.terminalReason = reason;
        failures.recordRecoveryFailure(mediaId, previous, reason);
        markLostCalls(mediaId, previous);
        save(mediaId, key, previous);
    }

    private void markLostCalls(Long mediaId, Work work) {
        if (calls != null && work != null) calls.markLostForAdmission(mediaId, work.admissionId);
    }

    private static boolean terminal(TaskStage stage) {
        return stage != null && stage.terminal();
    }

    private String terminalReason(Work work, long now) {
        if (work == null || work.stage == null || terminal(work.stage)) return null;
        if (!work.claimed) return null;
        if (work.attempts >= MAX_ATTEMPTS && work.leaseUntil <= now) {
            return "ANALYSIS_ATTEMPTS_EXHAUSTED";
        }
        if (now >= work.recoverUntil) return "ANALYSIS_RECOVERY_EXPIRED";
        return null;
    }

    private String revisionOrigin(AnalysisTaskMsg message, Work previous) {
        if (previous.revisionOriginAdmissionId != null) return previous.revisionOriginAdmissionId;
        if (previous.processOriginAdmissionId != null) return previous.processOriginAdmissionId;
        return message.getPriorAdmissionId() == null ? previous.admissionId : message.getPriorAdmissionId();
    }

    /**
     * 重放受理事务分别核验 plan 与 criticState 的写入者身份和输入指纹，
     * 保存可继承的阶段引用；旧工作没有引用时保留空集合按旧规则核对。
     */
    private void inheritStageRefs(AnalysisTaskMsg message, Work work, Work previous) {
        String fingerprint = sourceFingerprint(message.getMediaId());
        if (fingerprint == null) return;
        Set<String> writers = new HashSet<>();
        if (message.getPriorAdmissionId() != null) writers.add(message.getPriorAdmissionId());
        if (previous.admissionId != null) writers.add(previous.admissionId);
        if (previous.processOriginAdmissionId != null) writers.add(previous.processOriginAdmissionId);
        if (previous.revisionOriginAdmissionId != null) writers.add(previous.revisionOriginAdmissionId);
        if (previous.stageRefs != null) {
            previous.stageRefs.values().forEach(ref -> writers.add(ref.admissionId()));
        }
        String digest = AnalysisTaskKeys.goalDigest(work.goal, work.mode);
        for (String phase : INHERITABLE_PHASES) {
            String payload = checkpoints.findPayload(message.getMediaId(), "process:" + digest + ":" + phase);
            if (payload == null) continue;
            StoredStage stored;
            try {
                stored = json.readValue(payload, StoredStage.class);
            } catch (JsonProcessingException invalid) {
                continue;
            }
            if (stored == null || stored.admissionId == null || stored.executionId == null
                    || !fingerprint.equals(stored.inputFingerprint)
                    || !writers.contains(stored.admissionId)) continue;
            if (work.stageRefs == null) work.stageRefs = new java.util.HashMap<>();
            work.stageRefs.put(phase, new StageRef(stored.admissionId, stored.executionId));
        }
    }

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    private record StoredStage(String admissionId, String executionId, String inputFingerprint) { }

    /** Worker 写入可继承阶段时，在同一事务更新写入者引用，避免快照与引用一新一旧。 */
    public void writeProcessStage(FixedMaterialStore.Execution execution, String goal, AnalysisMode mode,
                                  String phase, Consumer<Work> write) {
        locked(execution.mediaId(), () -> {
            Work work = requireLocked(execution);
            if (!work.goal.equals(goal) || work.mode != mode || work.inputFingerprint == null
                    || !work.inputFingerprint.equals(sourceFingerprint(execution.mediaId()))) {
                throw unavailable("EXECUTION_INPUT_MISMATCH");
            }
            write.accept(work);
            if (work.stageRefs == null) work.stageRefs = new java.util.HashMap<>();
            work.stageRefs.put(phase, new StageRef(execution.admissionId(), execution.executionId()));
            persist(execution.mediaId(), execution.scope(), work);
            return null;
        });
    }

    private void markReplayRequeued(AnalysisTaskMsg message) {
        if (failures != null && message.getFailedTaskId() != null) {
            failures.markRequeued(message.getFailedTaskId(), message.getAdmissionId());
        }
    }

    private boolean replayBindingValid(AnalysisTaskMsg message) {
        return failures == null || message.getFailedTaskId() == null
                || failures.replayBoundTo(message.getFailedTaskId(), message.getAdmissionId());
    }

    /** 供管理员重放在媒体行锁内复核工作与清理旧重放绑定。 */
    public <T> T underMediaLock(Long mediaId, Supplier<T> action) {
        return locked(mediaId, action);
    }

    /** 消息是否仍对应持久工作记录；仅供毒消息/过时消息诊断，不改变任何工作状态。 */
    public boolean belongsToCurrentAdmission(AnalysisTaskMsg message) {
        return matches(current(message.getMediaId(), message.getUserGoal(),
                AnalysisMode.fromRequest(message.getMode())), message);
    }

    public void release(FixedMaterialStore.Execution execution) {
        locked(execution.mediaId(), () -> {
            Work work = load(execution.mediaId(), execution.scope());
            if (work != null && work.active(now()) && work.leaseUntil > 0
                    && execution.executionId().equals(work.executionId)) {
                work.leaseUntil = 0;
                persist(execution.mediaId(), execution.scope(), work);
            }
            return null;
        });
    }

    Work requireLocked(FixedMaterialStore.Execution execution) {
        Work work = load(execution.mediaId(), execution.scope());
        long now = now();
        if (work == null || !work.active(now) || work.leaseUntil <= now
                || work.recoverUntil != execution.deadlineMs()
                || !execution.admissionId().equals(work.admissionId)
                || !execution.executionId().equals(work.executionId)) {
            throw unavailable("EXECUTION_LOST");
        }
        return work;
    }

    private String sourceFingerprint(Long mediaId) {
        String fixed = media.lockById(mediaId).getFixedMaterialsFingerprint();
        if (fixed != null) return fixed;
        String payload = checkpoints.findPayload(mediaId, "media:context");
        if (payload == null) return null;
        try {
            VideoContext context = json.readValue(payload, VideoContext.class);
            if (context.binding() != null) return context.binding().fingerprint();
            return "legacy:" + FixedMaterialFingerprint.sha256(
                    json.writeValueAsString(context.withGoal("")).getBytes(StandardCharsets.UTF_8));
        } catch (JsonProcessingException error) {
            throw new FixedMaterialStore.MaterialCoordinationException("ANALYSIS_INPUT_READ_FAILED", error);
        }
    }

    private boolean matches(Work work, AnalysisTaskMsg message) {
        return work != null && work.configVersion == PROTOCOL && message.getProtocolVersion() == PROTOCOL
                && work.admissionId.equals(message.getAdmissionId()) && work.action.equals(message.getAction())
                && Objects.equals(work.failedTaskId, message.getFailedTaskId())
                && Objects.equals(work.priorAdmissionId, message.getPriorAdmissionId())
                && work.goal.equals(message.getUserGoal()) && work.mode.name().equals(message.getMode());
    }

    private <T> T locked(Long mediaId, Supplier<T> action) {
        return transactions.execute(status -> {
            var row = media.lockById(mediaId);
            if (row == null || Boolean.TRUE.equals(row.getDeleted())) throw rejected("MEDIA_UNAVAILABLE");
            return action.get();
        });
    }

    static String key(String goal, AnalysisMode mode) {
        return PREFIX + AnalysisTaskKeys.goalDigest(goal, mode);
    }

    Work load(Long mediaId, String key) {
        String payload = checkpoints.findPayload(mediaId, key);
        if (payload == null) return null;
        try {
            return json.readValue(payload, Work.class);
        } catch (JsonProcessingException error) {
            throw new FixedMaterialStore.MaterialCoordinationException("ANALYSIS_WORK_READ_FAILED", error);
        }
    }

    private void save(Long mediaId, String key, Work work) {
        work.version++;
        work.updatedAt = now();
        persist(mediaId, key, work);
    }

    private void persist(Long mediaId, String key, Work work) {
        try {
            checkpoints.upsertDue(mediaId, key, work.stage.name(), json.writeValueAsString(work),
                    dueAt(work));
        } catch (JsonProcessingException error) {
            throw new FixedMaterialStore.MaterialCoordinationException("ANALYSIS_WORK_WRITE_FAILED", error);
        }
    }

    /** 只让需要收敛的工作进入到期扫描，终态与首次未领取过期不占用索引。 */
    private LocalDateTime dueAt(Work work) {
        if (work == null || work.stage == null || terminal(work.stage)) return null;
        long due;
        if (!work.claimed) return null;
        if (work.attempts >= MAX_ATTEMPTS) {
            due = work.leaseUntil > 0 ? Math.min(work.leaseUntil, work.recoverUntil) : now();
        } else {
            due = work.recoverUntil;
        }
        return LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(due), clock.getZone());
    }

    private static FixedMaterialStore.MaterialCoordinationException unavailable(String reason) {
        return new FixedMaterialStore.MaterialCoordinationException(reason);
    }

    private static FixedMaterialStore.AuthorizationRejectedException rejected(String reason) {
        return new FixedMaterialStore.AuthorizationRejectedException(reason);
    }

    public enum Admission { CREATED, RESULT, UNKNOWN, ACTIVE, CONFIRMED }

    /** 客户端所见报告的作用域与完成身份，用于受理事务内复核。 */
    public record ExpectedReport(String goal, AnalysisMode mode, String completionId) { }

    public record Failure(int attempts, boolean retry) { }

    /** 完成事务中与结果绑定的报告资格；缺少资格的事实不能被跨媒体采用。 */
    public record ResultQualification(String ruleVersion, String contentKey) { }

    /** 一个阶段快照的可继承写入者身份。 */
    public record StageRef(String admissionId, String executionId) { }

    public record TerminalConvergence(Work work, String reason) { }

    /** 第三次尝试已结束但仍有后续投递时触发，不再进入业务处理。 */
    public static class AttemptsExhaustedException extends RuntimeException {
        public AttemptsExhaustedException() {
            super("三次有效尝试已结束");
        }
    }

    public static final class Work {
        public String goal;
        public AnalysisMode mode;
        public String action;
        public Long failedTaskId;
        public String priorAdmissionId;
        public String processOriginAdmissionId;
        public String revisionOriginAdmissionId;
        public String admissionId;
        public int configVersion;
        public AnalysisBudgetPolicy budgetPolicy;
        public long createdAt;
        public long firstClaimUntil;
        public long recoverUntil;
        public boolean claimed;
        public boolean revisionApplied;
        public String executionId;
        public long leaseUntil;
        public String inputFingerprint;
        public long completionSequence;
        public String completionId;
        /** 本次受理在派生准备前选定的路径：LOCAL 或 REPORT_REUSE。 */
        public String route;
        /** 完成结果的资格事实；旧记录为空，不能作为跨媒体候选。 */
        public String resultAction;
        public String resultFingerprint;
        public String resultContentKey;
        public String resultRuleVersion;
        public TaskStage stage;
        public String terminalReason;
        public int attempts;
        public Map<String, StageRef> stageRefs;
        public long version;
        public long updatedAt;

        boolean pending() {
            return stage == TaskStage.DISPATCH_PENDING;
        }

        boolean active(long now) {
            if (stage != null && stage.terminal()) return false;
            return now < (claimed ? recoverUntil : firstClaimUntil);
        }
    }
}
