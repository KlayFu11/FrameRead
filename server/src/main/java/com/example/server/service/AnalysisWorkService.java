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
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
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
    private static final long FIRST_CLAIM_MS = Duration.ofMinutes(5).toMillis();
    private static final long RECOVERY_MS = Duration.ofHours(6).toMillis();
    private static final long LEASE_MS = Duration.ofSeconds(120).toMillis();

    private final MediaFileMapper media;
    private final AgentCheckpointMapper checkpoints;
    private final ObjectMapper json;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final AnalysisBudgetSettings budget;

    @Autowired
    public AnalysisWorkService(MediaFileMapper media, AgentCheckpointMapper checkpoints, ObjectMapper json,
                               PlatformTransactionManager manager, AnalysisBudgetSettings budget) {
        this(media, checkpoints, json, manager, Clock.systemUTC(), budget);
    }

    AnalysisWorkService(MediaFileMapper media, AgentCheckpointMapper checkpoints, ObjectMapper json,
                        PlatformTransactionManager manager) {
        this(media, checkpoints, json, manager, Clock.systemUTC(), null);
    }

    AnalysisWorkService(MediaFileMapper media, AgentCheckpointMapper checkpoints, ObjectMapper json,
                        PlatformTransactionManager manager, Clock clock) {
        this(media, checkpoints, json, manager, clock, null);
    }

    AnalysisWorkService(MediaFileMapper media, AgentCheckpointMapper checkpoints, ObjectMapper json,
                        PlatformTransactionManager manager, Clock clock, AnalysisBudgetSettings budget) {
        this.media = media;
        this.checkpoints = checkpoints;
        this.json = json;
        this.transactions = new TransactionTemplate(manager);
        this.clock = clock;
        this.budget = budget;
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
            requireExpectedReport(message.getMediaId(), expectedReport);
            long now = now();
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
                work.completionSequence = previous.completionSequence;
                work.completionId = previous.completionId;
            }
            if (previous != null && message.getFailedTaskId() != null) {
                work.processOriginAdmissionId = previous.admissionId.equals(message.getPriorAdmissionId())
                        ? previous.admissionId : previous.processOriginAdmissionId;
                work.revisionApplied = previous.revisionApplied;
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
                if (previous.claimed || (previous.active(now()) && previous.stage == TaskStage.QUEUED)) {
                    return Admission.CONFIRMED;
                }
                return previous.active(now()) ? Admission.UNKNOWN : Admission.CREATED;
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
            if (!matches(work, message)) return false;
            if (work.claimed) return true;
            if (now() >= work.firstClaimUntil) return false;
            if (brokerConfirmed && work.pending()) {
                work.stage = TaskStage.QUEUED;
                save(message.getMediaId(), key, work);
            }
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
            if (!work.claimed) onFirstClaim.run();
            work.claimed = true;
            work.executionId = UUID.randomUUID().toString();
            work.leaseUntil = Math.min(work.recoverUntil, now + LEASE_MS);
            work.stage = TaskStage.CONSUMING;
            save(message.getMediaId(), key, work);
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
        finish(execution, write, true);
    }

    void finish(FixedMaterialStore.Execution execution, Runnable write) {
        finish(execution, () -> {
            write.run();
            return 0;
        }, false);
    }

    private void finish(FixedMaterialStore.Execution execution, LongSupplier write, boolean verifyInput) {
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
            work.stage = TaskStage.COMPLETED;
            work.leaseUntil = 0;
            save(execution.mediaId(), execution.scope(), work);
            return null;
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
            work.failures++;
            if (budget) work.stage = TaskStage.BUDGET_EXHAUSTED;
            else if (permanent || work.failures >= 3) {
                recordTerminal.accept(work.failures);
                work.stage = TaskStage.DEAD_LETTERED;
            }
            else work.stage = TaskStage.RETRYING;
            work.leaseUntil = 0;
            save(execution.mediaId(), execution.scope(), work);
            return new Failure(work.failures, work.stage == TaskStage.RETRYING);
        });
    }

    public boolean isDeadLetterPending(AnalysisTaskMsg message) {
        Work work = current(message.getMediaId(), message.getUserGoal(), AnalysisMode.fromRequest(message.getMode()));
        return matches(work, message) && work.stage == TaskStage.DEAD_LETTERED && !work.deadLetterPublished;
    }

    public void markDeadLetterPublished(AnalysisTaskMsg message) {
        Long mediaId = message.getMediaId();
        String key = key(message.getUserGoal(), AnalysisMode.fromRequest(message.getMode()));
        locked(mediaId, () -> {
            Work work = load(mediaId, key);
            if (matches(work, message) && work.stage == TaskStage.DEAD_LETTERED && !work.deadLetterPublished) {
                work.deadLetterPublished = true;
                persist(mediaId, key, work);
            }
            return null;
        });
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
            checkpoints.upsert(mediaId, key, work.stage.name(), json.writeValueAsString(work));
        } catch (JsonProcessingException error) {
            throw new FixedMaterialStore.MaterialCoordinationException("ANALYSIS_WORK_WRITE_FAILED", error);
        }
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

    public static final class Work {
        public String goal;
        public AnalysisMode mode;
        public String action;
        public Long failedTaskId;
        public String priorAdmissionId;
        public String processOriginAdmissionId;
        public String admissionId;
        public int configVersion;
        public AnalysisBudgetPolicy budgetPolicy;
        public long createdAt;
        public long firstClaimUntil;
        public long recoverUntil;
        public boolean claimed;
        public boolean revisionApplied;
        public boolean deadLetterPublished;
        public String executionId;
        public long leaseUntil;
        public String inputFingerprint;
        public long completionSequence;
        public String completionId;
        public TaskStage stage;
        public int failures;
        public long version;
        public long updatedAt;

        boolean pending() {
            return stage == TaskStage.DISPATCH_PENDING;
        }

        boolean active(long now) {
            if (stage == TaskStage.COMPLETED || stage == TaskStage.BUDGET_EXHAUSTED
                    || stage == TaskStage.DEAD_LETTERED || stage == TaskStage.FAILED) return false;
            return now < (claimed ? recoverUntil : firstClaimUntil);
        }
    }
}
