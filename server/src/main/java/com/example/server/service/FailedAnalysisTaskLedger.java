package com.example.server.service;

import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.entity.FailedAnalysisTask;
import com.example.server.mapper.FailedAnalysisTaskMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.regex.Pattern;

import static com.example.server.config.DatabaseClockConfig.DEFAULT_CLOCK;

/**
 * 失败台账的持久事实，包括业务失败、可重放绑定和失败通知状态。
 *
 * <p>该入口不依赖分析投递或工作协调，供工作受理、到期收敛和通知共用，
 * 避免管理员重放链路与消费者之间形成循环依赖。</p>
 */
@Service
public class FailedAnalysisTaskLedger {

    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_REQUEUED = "REQUEUED";
    public static final String NOTIFY_PENDING = "PENDING";
    public static final String NOTIFY_SENT = "SENT";
    public static final String NOTIFY_EXHAUSTED = "EXHAUSTED";
    public static final String NOTIFY_INVALID = "INVALID";
    public static final int MAX_NOTIFY_ATTEMPTS = 8;

    /** 毒消息可能连 mediaId 都没有，用哨兵值占位，保证台账可写、管理台可见。 */
    public static final long UNKNOWN_MEDIA_ID = -1L;

    private static final Pattern BEARER_SECRET = Pattern.compile(
            "(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]{8,}");
    private static final Pattern NAMED_SECRET = Pattern.compile(
            "(?i)((?:api[-_ ]?key|token|secret)\\s*[=:]\\s*)[^\\s,;]{8,}");
    private static final Pattern PREFIXED_SECRET = Pattern.compile(
            "(?i)sk-[A-Za-z0-9_-]{16,}");

    private final FailedAnalysisTaskMapper mapper;
    private final Clock clock;

    public FailedAnalysisTaskLedger(FailedAnalysisTaskMapper mapper) {
        this(mapper, DEFAULT_CLOCK);
    }

    @Autowired
    public FailedAnalysisTaskLedger(FailedAnalysisTaskMapper mapper, Clock clock) {
        this.clock = clock;
        this.mapper = mapper;
    }

    public Long record(AnalysisTaskMsg message, int attempts, Throwable error, String brokerMessageId) {
        Throwable root = rootCause(error);
        return insert(message.getMediaId(), message.getAction(), message.getMode(),
                recordableAdmission(message), message.getContentHash(), message.getUserGoal(),
                attempts, root.getClass().getSimpleName(), sanitizeError(root.getMessage()),
                brokerMessageId, true);
    }

    /** 可解码但无法匹配合法工作的消息只保留脱敏诊断，不形成可重放业务事实。 */
    public Long recordDiagnostic(AnalysisTaskMsg message, String brokerMessageId,
                                 String errorType, String errorMessage) {
        return insert(message == null ? null : message.getMediaId(),
                message == null ? null : message.getAction(),
                message == null ? null : message.getMode(),
                null,
                message == null ? null : message.getContentHash(),
                message == null ? null : message.getUserGoal(),
                0, errorType, sanitizeError(errorMessage), brokerMessageId, false);
    }

    /** 到期扫描或新受理替换旧工作前，为尚未收敛的有效受理补写失败事实。 */
    public Long recordRecoveryFailure(Long mediaId, AnalysisWorkService.Work work, String reason) {
        if (work == null) return null;
        AnalysisMode mode = work.mode == null ? AnalysisMode.GENERAL : work.mode;
        return insert(mediaId, work.action, mode.name(), work.admissionId, null, work.goal,
                work.attempts, "RecoveryTerminated", reason, null, true);
    }

    private Long insert(Long mediaId, String action, String mode, String admissionId,
                        String contentHash, String userGoal, int attempts,
                        String errorType, String errorMessage, String brokerMessageId,
                        boolean notify) {
        FailedAnalysisTask task = new FailedAnalysisTask();
        task.setMediaId(mediaId == null ? UNKNOWN_MEDIA_ID : mediaId);
        task.setAction(column(action, "UNKNOWN", 32));
        task.setMode(column(mode, "UNKNOWN", 32));
        task.setAdmissionId(admissionId);
        task.setContentHash(column(contentHash, "unknown", 128));
        task.setUserGoal(column(userGoal, "(消息缺少分析目标)", 500));
        task.setAttemptCount(attempts);
        task.setErrorType(column(errorType, "UnknownError", 128));
        task.setErrorMessage(errorMessage);
        task.setStatus(STATUS_FAILED);
        task.setBrokerMessageId(column(brokerMessageId, null, 64));
        task.setNotifyStatus(notify ? NOTIFY_PENDING : NOTIFY_SENT);
        task.setNotifyAttempts(0);
        LocalDateTime now = LocalDateTime.now(clock);
        task.setNotifyNextAt(notify ? now : null);
        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        mapper.insert(task);
        return task.getId();
    }

    private String recordableAdmission(AnalysisTaskMsg message) {
        String id = message.getAdmissionId();
        String goal = message.getUserGoal();
        if (message.getProtocolVersion() != AnalysisWorkService.PROTOCOL || id == null || id.length() != 36
                || message.getMediaId() == null || !message.hasSupportedAction()
                || message.getMode() == null || goal == null || goal.isBlank() || goal.length() > 500) return null;
        try {
            UUID.fromString(id);
            AnalysisMode.valueOf(message.getMode());
            return id;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    public FailedAnalysisTask require(Long id) {
        FailedAnalysisTask task = mapper.selectById(id);
        if (task == null) throw new NoSuchElementException("失败任务不存在");
        return task;
    }

    public FailedAnalysisTask findLatestForAdmission(Long mediaId, String admissionId) {
        if (mediaId == null || admissionId == null) return null;
        return mapper.findLatestForAdmission(mediaId, admissionId);
    }

    public List<FailedAnalysisTask> latest() {
        return mapper.selectList(new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<FailedAnalysisTask>()
                .orderByDesc("id")
                .last("LIMIT 100"));
    }

    public boolean bindReplay(Long id, String admissionId) {
        return mapper.bindReplay(id, admissionId, LocalDateTime.now(clock)) == 1;
    }

    public boolean resetReplayBinding(Long id, String admissionId) {
        return mapper.resetReplayBinding(id, admissionId) == 1;
    }

    public void markRequeued(Long id, String admissionId) {
        mapper.markRequeuedByGeneration(id, admissionId);
    }

    /** 当前台账是否仍绑定该重放受理；绑定被清理后旧消息不得继续领取或确认。 */
    public boolean replayBoundTo(Long id, String admissionId) {
        return id != null && admissionId != null && mapper.countReplayBinding(id, admissionId) > 0;
    }

    public List<FailedAnalysisTask> dueNotifications(LocalDateTime now, int limit) {
        return mapper.findNotifyDue(now, limit);
    }

    public boolean claimNotification(Long id, LocalDateTime now, LocalDateTime claimUntil) {
        return mapper.claimNotify(id, now, millis(claimUntil)) == 1;
    }

    public void markNotified(Long id, LocalDateTime claimUntil) {
        mapper.markNotified(id, millis(claimUntil), LocalDateTime.now(clock));
    }

    public void markNotifyRetry(Long id, LocalDateTime claimUntil, String error) {
        LocalDateTime next = LocalDateTime.now(clock).plusSeconds(backoffSeconds(id));
        mapper.markNotifyRetry(id, millis(claimUntil), next, sanitizeError(error));
    }

    /** 工作替换/媒体删除等失效判定不需要持有发送领取，直接结束待发通知。 */
    public void endNotification(Long id, String status, String reason) {
        mapper.endNotifyPending(id, status, sanitizeError(reason));
    }

    /** 领取与标记使用同一毫秒精度，避免 DATETIME(3) 截断导致条件不匹配。 */
    private static LocalDateTime millis(LocalDateTime value) {
        return value == null ? null : value.truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
    }

    private long backoffSeconds(Long id) {
        FailedAnalysisTask task = mapper.selectById(id);
        int attempts = task == null || task.getNotifyAttempts() == null ? 1 : task.getNotifyAttempts();
        return Math.min(600L, 5L << Math.min(6, Math.max(0, attempts - 1)));
    }

    private Throwable rootCause(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current;
    }

    private String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) return value;
        return value.substring(0, maxLength);
    }

    private String column(String value, String fallback, int maxLength) {
        String text = value == null || value.isBlank() ? fallback : value;
        return text == null ? null : (text.length() <= maxLength ? text : text.substring(0, maxLength));
    }

    public String sanitizeError(String value) {
        if (value == null) return null;
        String sanitized = BEARER_SECRET.matcher(value).replaceAll("$1****");
        sanitized = NAMED_SECRET.matcher(sanitized).replaceAll("$1****");
        sanitized = PREFIXED_SECRET.matcher(sanitized).replaceAll("****");
        return truncate(sanitized, 1_000);
    }
}
