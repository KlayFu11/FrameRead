package com.example.server.service;

import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.dto.TaskStage;
import com.example.server.entity.FailedAnalysisTask;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDateTime;

import static com.example.server.config.DatabaseClockConfig.DEFAULT_CLOCK;

/**
 * 已落库业务失败的有界通知补发。
 *
 * <p>Broker 重投与到期扫描共用台账条件领取；发送在事务外完成，只有收到明确确认才按领取条件
 * 标记。当前受理已替换或媒体已删除时结束补发并保留失效诊断。</p>
 */
@Service
public class FailureNotificationService {

    private static final Logger log = LoggerFactory.getLogger(FailureNotificationService.class);
    private static final int BATCH_SIZE = 32;
    private static final long CLAIM_LEASE_SECONDS = 60;

    private final FailedAnalysisTaskLedger ledger;
    private final AnalysisWorkService work;
    private final MediaLifecycleService lifecycle;
    private final RocketMQTemplate mq;
    private final String deadTopic;
    private final Clock clock;

    public FailureNotificationService(FailedAnalysisTaskLedger ledger, AnalysisWorkService work,
                                      MediaLifecycleService lifecycle, RocketMQTemplate mq, String deadTopic) {
        this(ledger, work, lifecycle, mq, deadTopic, DEFAULT_CLOCK);
    }

    @Autowired
    public FailureNotificationService(FailedAnalysisTaskLedger ledger,
                                      AnalysisWorkService work,
                                      MediaLifecycleService lifecycle,
                                      RocketMQTemplate mq,
                                      @Value("${rocketmq.topic.video-analysis-dead:video-analysis-dead-topic}")
                                      String deadTopic, Clock clock) {
        this.clock = clock;
        this.ledger = ledger;
        this.work = work;
        this.lifecycle = lifecycle;
        this.mq = mq;
        this.deadTopic = deadTopic;
    }

    /** Broker 重投时按同一受理补发尚未确认的失败通知。 */
    public void publishFor(AnalysisTaskMsg message) {
        if (message == null) return;
        FailedAnalysisTask task = ledger.findLatestForAdmission(message.getMediaId(), message.getAdmissionId());
        if (task == null || !FailedAnalysisTaskLedger.NOTIFY_PENDING.equals(task.getNotifyStatus())) return;
        publish(task);
    }

    public void publishById(Long id) {
        FailedAnalysisTask task = ledger.require(id);
        if (FailedAnalysisTaskLedger.NOTIFY_PENDING.equals(task.getNotifyStatus())) publish(task);
    }

    @Scheduled(fixedDelayString = "${frameread.failure-notify.scan-delay-ms:5000}")
    public void scanDue() {
        for (FailedAnalysisTask task : ledger.dueNotifications(LocalDateTime.now(clock), BATCH_SIZE)) {
            try {
                publish(task);
            } catch (RuntimeException error) {
                log.warn("failure_notification_scan_failed id={}", task.getId(), error);
            }
        }
    }

    void publish(FailedAnalysisTask task) {
        Long mediaId = task.getMediaId();
        if (mediaId == null || mediaId == FailedAnalysisTaskLedger.UNKNOWN_MEDIA_ID
                || !lifecycle.isActive(mediaId)) {
            ledger.endNotification(task.getId(), FailedAnalysisTaskLedger.NOTIFY_INVALID,
                    "MEDIA_UNAVAILABLE");
            return;
        }
        if (task.getAdmissionId() == null) {
            ledger.endNotification(task.getId(), FailedAnalysisTaskLedger.NOTIFY_INVALID,
                    "NO_VERIFIABLE_ADMISSION");
            return;
        }
        AnalysisMode mode;
        try {
            mode = AnalysisMode.valueOf(task.getMode());
        } catch (RuntimeException invalid) {
            ledger.endNotification(task.getId(), FailedAnalysisTaskLedger.NOTIFY_INVALID,
                    "UNKNOWN_MODE");
            return;
        }
        AnalysisWorkService.Work current = work.current(mediaId, task.getUserGoal(), mode);
        if (current == null || !task.getAdmissionId().equals(current.admissionId)
                || current.stage != TaskStage.DEAD_LETTERED) {
            ledger.endNotification(task.getId(), FailedAnalysisTaskLedger.NOTIFY_INVALID,
                    "WORK_REPLACED");
            return;
        }

        LocalDateTime now = LocalDateTime.now(clock);
        LocalDateTime claimUntil = now.plusSeconds(CLAIM_LEASE_SECONDS);
        if (!ledger.claimNotification(task.getId(), now, claimUntil)) return;

        AnalysisTaskMsg message = messageFor(task, mode);
        try {
            SendResult result = mq.syncSend(deadTopic, message);
            if (result != null && result.getSendStatus() == SendStatus.SEND_OK) {
                ledger.markNotified(task.getId(), claimUntil);
                return;
            }
            retryOrExhaust(task, claimUntil, "SEND_STATUS_UNCONFIRMED");
        } catch (RuntimeException error) {
            log.warn("failure_notification_unconfirmed id={} admissionId={}",
                    task.getId(), task.getAdmissionId(), error);
            retryOrExhaust(task, claimUntil, error.getClass().getSimpleName());
        }
    }

    private void retryOrExhaust(FailedAnalysisTask task, LocalDateTime claimUntil, String reason) {
        int attempts = task.getNotifyAttempts() == null ? 0 : task.getNotifyAttempts();
        if (attempts + 1 >= FailedAnalysisTaskLedger.MAX_NOTIFY_ATTEMPTS) {
            ledger.endNotification(task.getId(), FailedAnalysisTaskLedger.NOTIFY_EXHAUSTED, reason);
            return;
        }
        ledger.markNotifyRetry(task.getId(), claimUntil, reason);
    }

    private AnalysisTaskMsg messageFor(FailedAnalysisTask task, AnalysisMode mode) {
        AnalysisTaskMsg message = new AnalysisTaskMsg(task.getMediaId(), task.getAction(),
                task.getContentHash(), task.getUserGoal(), mode.name());
        message.setAdmissionId(task.getAdmissionId());
        message.setProtocolVersion(AnalysisWorkService.PROTOCOL);
        message.setFailedTaskId(task.getId());
        return message;
    }
}
