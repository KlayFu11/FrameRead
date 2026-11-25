package com.example.server.service;

import com.example.server.mapper.AgentCheckpointMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 没有后续投递时，按工作记录的索引化到期时间收敛失效受理。
 *
 * <p>每次短事务先锁有效媒体，再复核当前受理、租约、尝试次数和完成事实；
 * 收敛后复用同一失败台账通知路径。</p>
 */
@Service
public class AnalysisRecoveryScanner {

    private static final Logger log = LoggerFactory.getLogger(AnalysisRecoveryScanner.class);

    private final AgentCheckpointMapper checkpoints;
    private final AnalysisWorkService work;
    private final FailedAnalysisTaskLedger ledger;
    private final FailureNotificationService notifications;
    private final TaskEventService events;
    private final int batchSize;

    public AnalysisRecoveryScanner(AgentCheckpointMapper checkpoints,
                                   AnalysisWorkService work,
                                   FailedAnalysisTaskLedger ledger,
                                   FailureNotificationService notifications,
                                   TaskEventService events,
                                   @Value("${frameread.analysis-recovery.batch-size:32}") int batchSize) {
        this.checkpoints = checkpoints;
        this.work = work;
        this.ledger = ledger;
        this.notifications = notifications;
        this.events = events;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${frameread.analysis-recovery.scan-delay-ms:5000}")
    public void scanDue() {
        List<AgentCheckpointMapper.WorkDue> due;
        try {
            due = checkpoints.findWorkDue(work.localNow(), batchSize);
        } catch (RuntimeException error) {
            log.warn("analysis_recovery_due_scan_failed", error);
            return;
        }
        for (AgentCheckpointMapper.WorkDue row : due) {
            AtomicReference<Long> failureId = new AtomicReference<>();
            try {
                var converged = work.convergeDue(row.mediaId(), row.checkpointKey(), current ->
                        failureId.set(ledger.recordRecoveryFailure(row.mediaId(), current, current.terminalReason)));
                if (converged != null) {
                    if (failureId.get() != null) notifications.publishById(failureId.get());
                    events.signalAnalysis(row.mediaId(), converged.work().goal, converged.work().mode);
                }
            } catch (RuntimeException error) {
                log.warn("analysis_recovery_converge_failed mediaId={} key={}",
                        row.mediaId(), row.checkpointKey(), error);
            }
        }
    }
}
