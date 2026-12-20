package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.AgentCheckpointMapper;
import com.example.server.mapper.MediaFileMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;

/**
 * 媒体最新 Markdown 摘要的持久投影。
 *
 * <p>结果 Checkpoint 与摘要候选在完成事务中登记，摘要应用在提交后独立执行。候选带媒体内
 * 单调序号，补写始终在媒体行锁下核对当前序号，因此旧候选不能覆盖新成果。该服务不读取
 * 模型、不触发分析，也不承担消息重投。
 */
@Service
public class SummaryProjectionService {

    private static final Logger log = LoggerFactory.getLogger(SummaryProjectionService.class);
    private static final int DEFAULT_BATCH_SIZE = 32;
    private static final int MAX_ATTEMPTS = 8;
    private static final Duration BASE_BACKOFF = Duration.ofSeconds(5);
    private static final Duration MAX_BACKOFF = Duration.ofMinutes(10);

    private final MediaFileMapper media;
    private final AgentCheckpointMapper checkpoints;
    private final ObjectMapper json;
    private final MediaService mediaService;
    private final MediaLifecycleService lifecycle;
    private final AnalysisWorkService work;
    private final TransactionTemplate transactions;
    private final TransactionTemplate projectionTransactions;
    private final Clock clock;
    private final int batchSize;

    @org.springframework.beans.factory.annotation.Autowired
    public SummaryProjectionService(MediaFileMapper media,
                                   AgentCheckpointMapper checkpoints,
                                   ObjectMapper json,
                                   MediaService mediaService,
                                   MediaLifecycleService lifecycle,
                                   AnalysisWorkService work,
                                   PlatformTransactionManager manager,
                                   @Value("${frameread.analysis-summary.batch-size:32}") int batchSize,
                                   @Value("${frameread.db.timezone:Asia/Shanghai}") String dbTimezone) {
        this(media, checkpoints, json, mediaService, lifecycle, work, manager,
                Clock.system(ZoneId.of(dbTimezone)), batchSize);
    }

    SummaryProjectionService(MediaFileMapper media,
                            AgentCheckpointMapper checkpoints,
                            ObjectMapper json,
                            MediaService mediaService,
                            MediaLifecycleService lifecycle,
                            AnalysisWorkService work,
                            PlatformTransactionManager manager,
                            Clock clock,
                            int batchSize) {
        if (batchSize < 1 || batchSize > 500) throw new IllegalArgumentException("摘要补写批量范围无效");
        this.media = media;
        this.checkpoints = checkpoints;
        this.json = json;
        this.mediaService = mediaService;
        this.lifecycle = lifecycle;
        this.work = work;
        this.transactions = new TransactionTemplate(manager);
        this.projectionTransactions = new TransactionTemplate(manager);
        this.projectionTransactions.setPropagationBehavior(
                org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.clock = clock;
        this.batchSize = batchSize;
    }

    /** 在结果和工作完成标记同一事务中登记摘要候选指针。 */
    public long recordPending(FixedMaterialStore.Execution execution) {
        if (execution == null || execution.scope() == null || execution.scope().isBlank()) {
            throw new IllegalArgumentException("摘要候选缺少执行作用域");
        }
        Long mediaId = execution.mediaId();
        String scope = execution.scope();
        long sequence = transactions.execute(status -> {
            MediaFile row = lifecycle.lockActive(mediaId);
            long previous = row.getAnalysisSummarySequence() == null ? 0 : row.getAnalysisSummarySequence();
            long next = Math.addExact(previous, 1);
            int updated = media.recordSummaryPending(mediaId, next, scope, now());
            if (updated != 1) throw new NoSuchElementException("媒体摘要候选登记失败");
            afterCommit(() -> syncOne(mediaId, next));
            return next;
        });
        return sequence;
    }

    @Scheduled(fixedDelayString = "${frameread.analysis-summary.scan-delay-ms:5000}")
    public void scanDue() {
        List<Long> ids;
        try {
            ids = media.findSummaryDue(now(), batchSize);
        } catch (RuntimeException error) {
            log.warn("analysis_summary_due_scan_failed", error);
            return;
        }
        for (Long mediaId : ids) {
            try {
                MediaFile row = media.selectById(mediaId);
                if (row != null && row.getAnalysisSummaryPendingSequence() != null) {
                    syncOne(mediaId, row.getAnalysisSummaryPendingSequence());
                }
            } catch (RuntimeException error) {
                log.warn("analysis_summary_retry_failed mediaId={}", mediaId, error);
            }
        }
    }

    void syncOne(Long mediaId, long sequence) {
        Applied applied = null;
        try {
            applied = projectionTransactions.execute(status -> {
                MediaFile row = lifecycle.lockActive(mediaId);
                if (row.getAnalysisSummaryPendingSequence() == null
                        || row.getAnalysisSummaryPendingSequence() != sequence) return null;
                int attempts = row.getAnalysisSummaryAttempts() == null ? 0 : row.getAnalysisSummaryAttempts();
                if (attempts >= MAX_ATTEMPTS) return null;
                String scope = row.getAnalysisSummaryPendingScope();
                if (scope == null || scope.isBlank()) return null;
                AnalysisWorkService.Work current = work.load(mediaId, scope);
                if (current == null || current.completionSequence != sequence) {
                    media.invalidateSummaryPending(mediaId, scope, "WORK_REPLACED");
                    return null;
                }
                if (current.stage != com.example.server.dto.TaskStage.COMPLETED) {
                    if (current.stage != null && current.stage.terminal()) {
                        media.invalidateSummaryPending(mediaId, scope, "SUMMARY_WORK_NOT_COMPLETED");
                        return null;
                    }
                    // 修订等非终态进行中时按退避延迟重试，避免 scanDue 每 5 秒热循环导致批量饥饿。
                    throw new IllegalStateException("SUMMARY_WAIT_WORK_" + current.stage);
                }
                String resultKey = "goal:" + scope.substring(AnalysisWorkService.PREFIX.length()) + ":result";
                String payload = checkpoints.findPayload(mediaId, resultKey);
                AgentState state;
                try {
                    state = payload == null ? null : json.readValue(payload, AgentState.class);
                } catch (Exception invalid) {
                    throw new IllegalStateException("摘要结果 Checkpoint 无法读取", invalid);
                }
                if (state == null || state.result() == null || !Objects.equals(current.goal, state.goal())) {
                    media.invalidateSummaryPending(mediaId, scope, "SUMMARY_RESULT_INVALID");
                    return null;
                }
                String markdown = state.result().toMarkdown();
                if (markdown == null || markdown.isBlank()) throw new IllegalStateException("摘要结果为空");
                if (media.applySummary(mediaId, sequence, markdown) != 1) return null;
                afterCommit(() -> mediaService.invalidateUserList(row.getUserId()));
                return new Applied(row.getUserId());
            });
        } catch (NoSuchElementException deleted) {
            return;
        } catch (RuntimeException error) {
            scheduleRetry(mediaId, sequence, error);
        }
        if (applied != null) log.debug("analysis_summary_applied mediaId={} sequence={}", mediaId, sequence);
    }

    private void scheduleRetry(Long mediaId, long sequence, RuntimeException failure) {
        try {
            projectionTransactions.executeWithoutResult(status -> {
                MediaFile row = media.lockById(mediaId);
                if (row == null || Boolean.TRUE.equals(row.getDeleted())
                        || row.getAnalysisSummaryPendingSequence() == null
                        || row.getAnalysisSummaryPendingSequence() != sequence) return;
                int attempts = row.getAnalysisSummaryAttempts() == null ? 0 : row.getAnalysisSummaryAttempts();
                int nextAttempts = Math.min(MAX_ATTEMPTS, attempts + 1);
                LocalDateTime nextAt = nextAttempts >= MAX_ATTEMPTS
                        ? null : now().plus(backoff(nextAttempts));
                media.markSummaryRetry(mediaId, sequence, nextAt, diagnostic(failure), MAX_ATTEMPTS);
            });
        } catch (RuntimeException retryFailure) {
            failure.addSuppressed(retryFailure);
            log.warn("analysis_summary_retry_marker_failed mediaId={} sequence={}", mediaId, sequence, failure);
        }
    }

    private Duration backoff(int attempts) {
        long multiplier = 1L << Math.min(7, Math.max(0, attempts - 1));
        Duration delay = BASE_BACKOFF.multipliedBy(multiplier);
        return delay.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : delay;
    }

    private String diagnostic(Throwable error) {
        return "SUMMARY_PROJECTION_FAILED:" + error.getClass().getSimpleName();
    }

    private LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    private void afterCommit(Runnable action) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { action.run(); }
        });
    }

    private record Applied(Long userId) { }
}
