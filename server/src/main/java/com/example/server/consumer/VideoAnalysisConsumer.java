package com.example.server.consumer;

import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.service.AgentCheckpointService;
import com.example.server.service.AgentLoopService;
import com.example.server.service.AiService;
import com.example.server.service.AnalysisWorkService;
import com.example.server.service.FailedAnalysisTaskService;
import com.example.server.service.FailureNotificationService;
import com.example.server.service.FixedMaterialStore;
import com.example.server.service.MaterialLeaseHeartbeat;
import com.example.server.service.TaskEventService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.common.message.MessageExt;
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
public class VideoAnalysisConsumer implements RocketMQListener<MessageExt> {
    private static final Logger log = LoggerFactory.getLogger(VideoAnalysisConsumer.class);
    private final AiService ai;
    private final AnalysisWorkService work;
    private final AgentCheckpointService checkpoints;
    private final RocketMQTemplate mq;
    private final FailedAnalysisTaskService failedTasks;
    private final FailureNotificationService notifications;
    private final TaskEventService events;
    private final ObjectMapper json;
    private final String deadTopic;

    public VideoAnalysisConsumer(AiService ai, AnalysisWorkService work, AgentCheckpointService checkpoints,
                                 RocketMQTemplate mq, FailedAnalysisTaskService failedTasks,
                                 FailureNotificationService notifications, TaskEventService events,
                                 ObjectMapper json,
                                 @Value("${rocketmq.topic.video-analysis-dead:video-analysis-dead-topic}") String deadTopic) {
        this.ai = ai;
        this.work = work;
        this.checkpoints = checkpoints;
        this.mq = mq;
        this.failedTasks = failedTasks;
        this.notifications = notifications;
        this.events = events;
        this.json = json;
        this.deadTopic = deadTopic;
    }

    @Override
    public void onMessage(MessageExt envelope) {
        AnalysisTaskMsg message;
        try {
            message = json.readValue(envelope.getBody(), AnalysisTaskMsg.class);
        } catch (Exception undecodable) {
            // 解码失败交给 Broker 有限重投与死信追踪；业务状态完全不动。
            log.warn("video_analysis_undecodable brokerMsgId={} reason={}",
                    envelope.getMsgId(), undecodable.getMessage());
            throw new IllegalStateException("分析消息无法解码", undecodable);
        }
        handle(message, envelope.getMsgId());
    }

    /** 供单元测试直接驱动已解码消息。 */
    public void onMessage(AnalysisTaskMsg message) {
        handle(message, null);
    }

    private void handle(AnalysisTaskMsg message, String brokerMessageId) {
        if (message != null && message.getProtocolVersion() != AnalysisWorkService.PROTOCOL) {
            log.warn("video_analysis_unsupported_protocol mediaId={} protocolVersion={}",
                    message.getMediaId(), message.getProtocolVersion());
            return;
        }
        AnalysisMode mode;
        try {
            mode = validate(message);
        } catch (IllegalArgumentException error) {
            log.warn("video_analysis_invalid_message brokerMsgId={} reason={}",
                    brokerMessageId, error.getMessage());
            if (message != null) deadLetter(message, error, brokerMessageId);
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
            if ("EXECUTION_EXPIRED".equals(stale.getMessage())) {
                convergeExhausted(message, brokerMessageId);
            } else if (!work.belongsToCurrentAdmission(message)) {
                // 可解码但无法匹配当前合法工作：只留脱敏诊断，不触碰其他工作状态。
                failedTasks.recordDiagnostic(message, brokerMessageId, "UnmatchedWork",
                        stale.getMessage());
            }
            return;
        } catch (AnalysisWorkService.AttemptsExhaustedException exhausted) {
            convergeExhausted(message, brokerMessageId);
            return;
        }
        events.signalAnalysis(id, goal, mode);
        if (execution == null) {
            notifications.publishFor(message);
            return;
        }

        try (var heartbeat = new MaterialLeaseHeartbeat(() -> work.renew(execution))) {
            if (message.isRevision() && work.revisionNeedsApply(execution)) {
                ai.requireMaterialContext(id);
                work.applyRevision(execution, current -> {
                    String origin = current.revisionOriginAdmissionId != null
                            ? current.revisionOriginAdmissionId : current.processOriginAdmissionId;
                    if (!checkpoints.beginStagedRevision(id, goal, mode,
                            current.admissionId, origin)) {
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
            FixedMaterialStore.MaterialCoordinationException coordination = findMaterialCoordination(error);
            if (coordination != null) {
                if (!work.completed(execution)) throw coordination;
                return;
            }
            if (work.completed(execution)) {
                log.warn("analysis_after_completion_failed mediaId={} admissionId={}", id, execution.admissionId(), error);
                return;
            }
            boolean budget = error instanceof AgentLoopService.BudgetExceededException;
            java.util.concurrent.atomic.AtomicReference<Long> failureId =
                    new java.util.concurrent.atomic.AtomicReference<>();
            var failure = work.fail(execution, permanent(error), budget,
                    attempts -> failureId.set(failedTasks.record(message, attempts, error, brokerMessageId)));
            if (failure.retry()) throw new IllegalStateException("视频分析等待消息队列重试", error);
            if (!budget && failureId.get() != null) notifications.publishById(failureId.get());
        } finally {
            try {
                work.release(execution);
            } catch (RuntimeException error) {
                log.warn("analysis_release_failed mediaId={} admissionId={}", id, execution.admissionId(), error);
            }
            events.signalAnalysis(id, goal, mode);
        }
    }

    /** 第三次尝试或恢复期限已过时，只收敛当前受理的失败事实与通知。 */
    private void convergeExhausted(AnalysisTaskMsg message, String brokerMessageId) {
        java.util.concurrent.atomic.AtomicReference<Long> failureId =
                new java.util.concurrent.atomic.AtomicReference<>();
        try {
            var converged = work.convergeExhausted(message, current ->
                    failureId.set(failedTasks.record(message, current.attempts,
                            new IllegalStateException(current.terminalReason), brokerMessageId)));
            if (converged != null) {
                if (failureId.get() != null) notifications.publishById(failureId.get());
                events.signalAnalysis(message.getMediaId(), message.getUserGoal(),
                        AnalysisMode.fromRequest(message.getMode()));
            }
        } catch (RuntimeException error) {
            log.warn("analysis_convergence_failed mediaId={} admissionId={}",
                    message.getMediaId(), message.getAdmissionId(), error);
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

    private void deadLetter(AnalysisTaskMsg message, Exception error, String brokerMessageId) {
        boolean recorded = false;
        try {
            failedTasks.recordDiagnostic(message, brokerMessageId,
                    error.getClass().getSimpleName(), error.getMessage());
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

    private FixedMaterialStore.MaterialCoordinationException findMaterialCoordination(Throwable error) {
        for (int depth = 0; error != null && depth < 16; depth++, error = error.getCause()) {
            if (error instanceof FixedMaterialStore.MaterialCoordinationException coordination) {
                return coordination;
            }
            if (error.getCause() == error) break;
        }
        return null;
    }

    private boolean permanent(Throwable error) {
        for (int depth = 0; error != null && depth < 16; depth++, error = error.getCause()) {
            if (error instanceof IllegalArgumentException || error instanceof SecurityException
                    || error instanceof NoSuchElementException) return true;
        }
        return false;
    }
}
