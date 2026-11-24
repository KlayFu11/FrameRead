package com.example.server.consumer;

import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.service.AgentCheckpointService;
import com.example.server.service.AgentLoopService;
import com.example.server.service.AiService;
import com.example.server.service.AnalysisWorkService;
import com.example.server.service.FailedAnalysisTaskService;
import com.example.server.service.FixedMaterialStore;
import com.example.server.service.MaterialLeaseHeartbeat;
import com.example.server.service.TaskEventService;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.NoSuchElementException;

@Component
@RocketMQMessageListener(
        topic = "${rocketmq.topic.video-analysis:video-analysis-topic}",
        consumerGroup = "${rocketmq.consumer.group:video-analysis-group}",
        maxReconsumeTimes = 32)
public class VideoAnalysisConsumer implements RocketMQListener<AnalysisTaskMsg> {
    private static final Logger log = LoggerFactory.getLogger(VideoAnalysisConsumer.class);
    private final AiService ai;
    private final AnalysisWorkService work;
    private final AgentCheckpointService checkpoints;
    private final RocketMQTemplate mq;
    private final FailedAnalysisTaskService failedTasks;
    private final TaskEventService events;
    private final String deadTopic;

    public VideoAnalysisConsumer(AiService ai, AnalysisWorkService work, AgentCheckpointService checkpoints,
                                 RocketMQTemplate mq, FailedAnalysisTaskService failedTasks, TaskEventService events,
                                 @Value("${rocketmq.topic.video-analysis-dead:video-analysis-dead-topic}") String deadTopic) {
        this.ai = ai;
        this.work = work;
        this.checkpoints = checkpoints;
        this.mq = mq;
        this.failedTasks = failedTasks;
        this.events = events;
        this.deadTopic = deadTopic;
    }

    @Override
    public void onMessage(AnalysisTaskMsg message) {
        if (message != null && message.getProtocolVersion() != AnalysisWorkService.PROTOCOL) {
            log.warn("video_analysis_unsupported_protocol mediaId={} protocolVersion={}",
                    message.getMediaId(), message.getProtocolVersion());
            return;
        }
        AnalysisMode mode;
        try {
            mode = validate(message);
        } catch (IllegalArgumentException error) {
            log.warn("video_analysis_invalid_message reason={}", error.getMessage());
            if (message != null) deadLetter(message, 0, error);
            return;
        }
        Long id = message.getMediaId();
        String goal = message.getUserGoal();
        FixedMaterialStore.Execution execution;
        try {
            execution = work.claim(message, () -> {
                if (!message.isRevision()) checkpoints.suppressLegacyResult(id, goal, mode);
            });
        } catch (FixedMaterialStore.AuthorizationRejectedException stale) {
            log.info("video_analysis_unclaimed mediaId={} admissionId={} reason={}",
                    id, message.getAdmissionId(), stale.getMessage());
            return;
        }
        events.signalAnalysis(id, goal, mode);
        if (execution == null) {
            publishPendingDeadLetter(message);
            return;
        }

        try (var heartbeat = new MaterialLeaseHeartbeat(() -> work.renew(execution))) {
            if (message.isRevision() && work.revisionNeedsApply(execution)) {
                ai.requireMaterialContext(id);
                work.applyRevision(execution, current -> {
                    if (!checkpoints.beginStagedRevision(id, goal, mode,
                            current.admissionId, current.processOriginAdmissionId)) {
                        throw new IllegalStateException("修订计划暂存记录缺失或不属于本次受理");
                    }
                    checkpoints.suppressLegacyResult(id, goal, mode);
                });
            }
            heartbeat.check();
            ai.asyncAnalyze(id, goal, mode, execution);
            if (!work.completed(execution)) {
                throw new FixedMaterialStore.MaterialCoordinationException("ANALYSIS_COMPLETION_NOT_CONFIRMED");
            }
        } catch (FixedMaterialStore.MaterialCoordinationException error) {
            if (!work.completed(execution)) throw error;
        } catch (Exception error) {
            if (work.completed(execution)) {
                log.warn("analysis_after_completion_failed mediaId={} admissionId={}", id, execution.admissionId(), error);
                return;
            }
            boolean budget = error instanceof AgentLoopService.BudgetExceededException;
            var failure = work.fail(execution, permanent(error), budget,
                    attempts -> failedTasks.record(message, attempts, error));
            if (failure.retry()) throw new IllegalStateException("视频分析等待消息队列重试", error);
            if (!budget) publishPendingDeadLetter(message);
        } finally {
            try {
                work.release(execution);
            } catch (RuntimeException error) {
                log.warn("analysis_release_failed mediaId={} admissionId={}", id, execution.admissionId(), error);
            }
            events.signalAnalysis(id, goal, mode);
        }
    }

    private void publishPendingDeadLetter(AnalysisTaskMsg message) {
        if (!work.isDeadLetterPending(message)) return;
        try {
            var result = mq.syncSend(deadTopic, message);
            if (result == null || result.getSendStatus() != SendStatus.SEND_OK) {
                throw new IllegalStateException("失败主题发布未获确认");
            }
            work.markDeadLetterPublished(message);
        } catch (RuntimeException error) {
            log.warn("analysis_dead_letter_unconfirmed mediaId={} admissionId={}",
                    message.getMediaId(), message.getAdmissionId(), error);
            throw error;
        }
    }

    private AnalysisMode validate(AnalysisTaskMsg message) {
        if (message == null || message.getMediaId() == null || message.getMediaId() <= 0
                || !message.hasSupportedAction() || message.getUserGoal() == null || message.getUserGoal().isBlank()
                || message.getAdmissionId() == null || message.getAdmissionId().isBlank()
                || message.getMode() == null || message.getMode().isBlank()) {
            throw new IllegalArgumentException("INVALID_ANALYSIS_MESSAGE");
        }
        return AnalysisMode.fromRequest(message.getMode());
    }

    private void deadLetter(AnalysisTaskMsg message, int attempts, Exception error) {
        boolean recorded = false;
        try {
            failedTasks.record(message, attempts, error);
            recorded = true;
        } catch (RuntimeException recordError) {
            log.error("failed_analysis_record_failed mediaId={}", message.getMediaId(), recordError);
        }
        try {
            mq.convertAndSend(deadTopic, message);
        } catch (RuntimeException dispatchError) {
            log.error("failed_analysis_dead_letter_failed mediaId={}", message.getMediaId(), dispatchError);
            if (!recorded) throw dispatchError;
        }
    }

    private boolean permanent(Throwable error) {
        for (int depth = 0; error != null && depth < 16; depth++, error = error.getCause()) {
            if (error instanceof IllegalArgumentException || error instanceof SecurityException
                    || error instanceof NoSuchElementException) return true;
        }
        return false;
    }
}
