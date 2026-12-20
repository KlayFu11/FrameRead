package com.example.server.service;

import com.example.server.common.ErrorCode;
import com.example.server.dto.AgentFeedback;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.entity.MediaFile;
import com.example.server.exception.BusinessException;
import com.example.server.utils.AnalysisTaskKeys;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.redisson.api.RRateLimiter;
import org.redisson.api.RateIntervalUnit;
import org.redisson.api.RateType;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import org.apache.rocketmq.client.producer.SendStatus;
import org.springframework.messaging.support.MessageBuilder;

import java.util.function.Supplier;

@Service
public class AnalysisDispatchService {

    private static final Logger log = LoggerFactory.getLogger(AnalysisDispatchService.class);
    private static final int USER_REQUESTS_PER_MINUTE = 5;
    private static final int GLOBAL_REQUESTS_PER_MINUTE = 30;
    private static final long SEND_TIMEOUT_MS = 3_000;

    private final AiService aiService;
    private final MediaService mediaService;
    private final RocketMQTemplate rocketMQTemplate;
    private final RedissonClient redissonClient;
    private final TaskEventService taskEventService;
    private final String analysisTopic;
    private final AnalysisWorkService work;
    private final AgentCheckpointService checkpoints;
    private final FailedAnalysisTaskLedger failedTasks;

    public AnalysisDispatchService(AiService aiService,
                                   MediaService mediaService,
                                   RocketMQTemplate rocketMQTemplate,
                                   RedissonClient redissonClient,
                                   TaskEventService taskEventService,
                                   AnalysisWorkService work,
                                   AgentCheckpointService checkpoints,
                                   FailedAnalysisTaskLedger failedTasks,
                                   @Value("${rocketmq.topic.video-analysis:video-analysis-topic}")
                                   String analysisTopic) {
        this.aiService = aiService;
        this.mediaService = mediaService;
        this.rocketMQTemplate = rocketMQTemplate;
        this.redissonClient = redissonClient;
        this.taskEventService = taskEventService;
        this.work = work;
        this.checkpoints = checkpoints;
        this.failedTasks = failedTasks;
        this.analysisTopic = analysisTopic;
    }

    /** 兼容旧调用方:未指定模式时按 GENERAL 提交。 */
    public SubmissionResult submit(MediaFile mediaFile, String goal, AgentFeedback revision) {
        return submit(mediaFile, goal, revision, AnalysisMode.GENERAL);
    }

    public SubmissionResult submit(MediaFile mediaFile, String goal, AgentFeedback revision, AnalysisMode mode) {
        return submit(mediaFile, goal, revision, mode, null);
    }

    /**
     * @param expectedReportId 客户端所见报告的完成身份；仅修订使用，为空时按原作用域入口处理
     */
    public SubmissionResult submit(MediaFile mediaFile, String goal, AgentFeedback revision, AnalysisMode mode,
                                   String expectedReportId) {
        AnalysisMode resolvedMode = mode == null ? AnalysisMode.GENERAL : mode;
        String action = revision == null ? AnalysisTaskMsg.START_ANALYSIS : AnalysisTaskMsg.REVISE_ANALYSIS;
        return submit(mediaFile, goal, revision, resolvedMode, action, null, null,
                revision == null ? null : expectedReportId);
    }

    public SubmissionResult dispatchReplay(MediaFile mediaFile, String goal, AnalysisMode mode, String action,
                                           Long failedTaskId, String priorAdmissionId) {
        return submit(mediaFile, goal, null, mode, action, failedTaskId, priorAdmissionId, null);
    }

    private SubmissionResult submit(MediaFile mediaFile, String goal, AgentFeedback revision, AnalysisMode mode,
                                    String action, Long failedTaskId, String priorAdmissionId,
                                    String expectedReportId) {
        Long mediaId = mediaFile.getId();
        MediaFile owned = mediaService.requireOwnedMedia(mediaId, mediaFile.getUserId());
        MediaFile effective = owned != null ? owned : mediaFile;
        AnalysisWorkService.ExpectedReport expectedReport = expectedReport(revision, mode, expectedReportId);
        if (expectedReport != null) requireSameReport(mediaId, expectedReport);
        boolean ordinary = revision == null && failedTaskId == null;
        var message = new AnalysisTaskMsg(mediaId, action, "media-" + mediaId, goal, mode.name());
        message.setFailedTaskId(failedTaskId);
        message.setPriorAdmissionId(priorAdmissionId);
        Supplier<Boolean> resultApplicable = () -> ordinary && checkpoints.loadResult(mediaId, goal, mode) != null;
        SubmissionResult alreadySubmitted = existingResult(work.inspect(message, resultApplicable));
        if (alreadySubmitted != null) return alreadySubmitted;
        if (AnalysisTaskMsg.REVISE_ANALYSIS.equals(action)
                || effective.getFixedMaterialsFingerprint() != null
                || hasSummary(effective)
                || checkpoints.loadContext(mediaId) != null) {
            aiService.requireInteractiveMaterialContext(mediaId);
        }
        if (!tryAcquireQuota(mediaFile.getUserId())) return SubmissionResult.RATE_LIMITED;
        message.setContentHash(contentHash(mediaId));
        var admission = work.admit(message, resultApplicable,
                () -> {
                    if (revision != null) aiService.stageRevision(revision, mode, message.getAdmissionId());
                    if (ordinary) checkpoints.suppressLegacyResult(mediaId, goal, mode);
                    if (failedTaskId != null && !failedTasks.bindReplay(failedTaskId, message.getAdmissionId())) {
                        throw new BusinessException(ErrorCode.CONFLICT,
                                "失败任务重放绑定已变化，请刷新后重试");
                    }
                }, expectedReport);
        alreadySubmitted = existingResult(admission);
        if (alreadySubmitted != null) return alreadySubmitted;

        boolean confirmed = false;
        try {
            var sent = rocketMQTemplate.syncSend(analysisTopic, MessageBuilder.withPayload(message).build(),
                    SEND_TIMEOUT_MS);
            confirmed = sent != null && sent.getSendStatus() == SendStatus.SEND_OK;
        } catch (RuntimeException e) {
            log.warn("analysis_dispatch_confirmation_unknown mediaId={} admissionId={}",
                    mediaId, message.getAdmissionId(), e);
        }

        boolean accepted;
        try {
            accepted = work.confirm(message, confirmed);
        } catch (RuntimeException error) {
            log.warn("analysis_dispatch_confirmation_unavailable mediaId={}", mediaId, error);
            accepted = false;
        }
        taskEventService.signalAnalysis(mediaId, goal, mode);
        return accepted ? SubmissionResult.ACCEPTED : SubmissionResult.UNKNOWN;
    }

    /** 修订前核对客户端所见报告仍是该作用域当前已提交成果。 */
    private void requireSameReport(Long mediaId, AnalysisWorkService.ExpectedReport expected) {
        String current = work.reportCompletionId(mediaId, expected.goal(), expected.mode());
        if (!expected.completionId().equals(current)) {
            throw new BusinessException(ErrorCode.CONFLICT, "报告已更新，请刷新后重试", "REPORT_CHANGED");
        }
    }

    private boolean hasSummary(MediaFile mediaFile) {
        return mediaFile.getAiSummary() != null && !mediaFile.getAiSummary().isBlank();
    }

    private AnalysisWorkService.ExpectedReport expectedReport(AgentFeedback revision, AnalysisMode mode,
                                                             String expectedReportId) {
        if (revision == null || expectedReportId == null || expectedReportId.isBlank()) return null;
        String originalGoal = revision.goal() == null ? null : revision.goal().trim();
        if (originalGoal == null || originalGoal.isBlank()) return null;
        return new AnalysisWorkService.ExpectedReport(originalGoal, revision.originalMode(mode), expectedReportId);
    }

    private SubmissionResult existingResult(AnalysisWorkService.Admission admission) {
        return switch (admission) {
            case UNKNOWN -> SubmissionResult.UNKNOWN;
            case ACTIVE -> SubmissionResult.DUPLICATE;
            case RESULT -> SubmissionResult.RESULT;
            case CONFIRMED -> SubmissionResult.ACCEPTED;
            case CREATED -> null;
        };
    }

    public boolean isActive(Long mediaId, String goal) {
        return isActive(mediaId, goal, AnalysisMode.GENERAL);
    }

    public boolean isActive(Long mediaId, String goal, AnalysisMode mode) {
        if (!mediaService.exists(mediaId)) return false;
        var existing = work.current(mediaId, goal, mode);
        return existing != null && existing.active(work.now());
    }

    /**
     * 追问和证据检索同样会触发模型调用，统一复用分析配额，避免绕过成本护栏。
     */
    public void requireAiQuota(Long userId) {
        try {
            if (!tryAcquireQuota(userId)) {
                throw new BusinessException(ErrorCode.RATE_LIMITED, "AI 请求过于频繁，请稍后再试");
            }
        } catch (BusinessException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("ai_rate_limiter_unavailable userId={}", userId, e);
            throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "AI 服务限流器暂不可用，请稍后再试");
        }
    }

    private boolean tryAcquireQuota(Long userId) {
        RRateLimiter userLimiter = redissonClient.getRateLimiter("limit:ai:user:" + userId);
        userLimiter.trySetRate(RateType.OVERALL, USER_REQUESTS_PER_MINUTE, 1, RateIntervalUnit.MINUTES);
        if (!userLimiter.tryAcquire()) return false;

        RRateLimiter globalLimiter = redissonClient.getRateLimiter("limit:ai:global");
        globalLimiter.trySetRate(
                RateType.OVERALL, GLOBAL_REQUESTS_PER_MINUTE, 1, RateIntervalUnit.MINUTES);
        return globalLimiter.tryAcquire();
    }

    private String contentHash(Long mediaId) {
        return AnalysisTaskKeys.normalizeContentHash(
                mediaId, mediaService.contentHash(mediaId));
    }

    public enum SubmissionResult {
        ACCEPTED,
        RESULT,
        UNKNOWN,
        RATE_LIMITED,
        DUPLICATE,
        FAILED
    }
}
