package com.example.server.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.example.server.common.ErrorCode;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.entity.FailedAnalysisTask;
import com.example.server.exception.BusinessException;
import com.example.server.mapper.FailedAnalysisTaskMapper;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
public class FailedAnalysisTaskService {

    private static final String STATUS_FAILED = "FAILED";
    /** 毒消息可能连 mediaId 都没有，用哨兵值占位，保证台账可写、管理台可见。 */
    private static final long UNKNOWN_MEDIA_ID = -1L;
    private static final Pattern BEARER_SECRET = Pattern.compile(
            "(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]{8,}");
    private static final Pattern NAMED_SECRET = Pattern.compile(
            "(?i)((?:api[-_ ]?key|token|secret)\\s*[=:]\\s*)[^\\s,;]{8,}");
    private static final Pattern PREFIXED_SECRET = Pattern.compile(
            "(?i)sk-[A-Za-z0-9_-]{16,}");

    private final FailedAnalysisTaskMapper taskMapper;
    private final AnalysisDispatchService dispatch;
    private final MediaLifecycleService lifecycle;

    public FailedAnalysisTaskService(FailedAnalysisTaskMapper taskMapper,
                                     AnalysisDispatchService dispatch,
                                     MediaLifecycleService lifecycle) {
        this.taskMapper = taskMapper;
        this.dispatch = dispatch;
        this.lifecycle = lifecycle;
    }

    public void record(AnalysisTaskMsg message, long attempts, Throwable error) {
        Throwable root = rootCause(error);
        FailedAnalysisTask task = new FailedAnalysisTask();
        // 台账各列都是 NOT NULL，而毒消息恰恰可能缺字段、或 goal 超过列宽。
        // 这里补占位值并按列宽截断：写台账本身失败的话，失败任务就彻底没有排查抓手了。
        task.setMediaId(message.getMediaId() == null ? UNKNOWN_MEDIA_ID : message.getMediaId());
        task.setAction(column(message.getAction(), "UNKNOWN", 32));
        String mode = message.getMode();
        task.setMode(column(mode, "UNKNOWN", 32));
        task.setAdmissionId(recordableAdmission(message));
        task.setContentHash(column(message.getContentHash(), "unknown", 128));
        task.setUserGoal(column(message.getUserGoal(), "(消息缺少分析目标)", 500));
        task.setAttemptCount((int) attempts);
        task.setErrorType(column(root.getClass().getSimpleName(), "UnknownError", 128));
        task.setErrorMessage(sanitizeError(root.getMessage()));
        task.setStatus(STATUS_FAILED);
        task.setCreatedAt(LocalDateTime.now());
        task.setUpdatedAt(LocalDateTime.now());
        taskMapper.insert(task);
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

    /** 补齐 NOT NULL 列并截断到列宽，避免台账写入因缺字段或超长而失败。 */
    private String column(String value, String fallback, int maxLength) {
        String text = value == null || value.isBlank() ? fallback : value;
        return text.length() <= maxLength ? text : text.substring(0, maxLength);
    }

    public List<FailedAnalysisTask> latest() {
        return taskMapper.selectList(new QueryWrapper<FailedAnalysisTask>()
                .orderByDesc("id")
                .last("LIMIT 100"));
    }

    public void replay(Long id) {
        FailedAnalysisTask task = taskMapper.selectById(id);
        if (task == null) throw new NoSuchElementException("失败任务不存在");
        if (!STATUS_FAILED.equals(task.getStatus())) {
            throw new IllegalArgumentException("该失败任务已经重放");
        }
        if (task.getMediaId() == null || task.getMediaId() == UNKNOWN_MEDIA_ID
                || !AnalysisTaskMsg.isSupportedAction(task.getAction())) {
            throw new IllegalArgumentException("该记录来自非法任务消息，缺少可重放的原始参数");
        }
        var media = lifecycle.requireActive(task.getMediaId());
        if (task.getAdmissionId() == null || task.getMode() == null) {
            throw new BusinessException(ErrorCode.CONFLICT, "无法核实原任务受理记录，该失败记录仅供诊断");
        }
        AnalysisMode mode = AnalysisMode.valueOf(task.getMode());
        var result = dispatch.dispatchReplay(media, task.getUserGoal(), mode, task.getAction(), id, task.getAdmissionId());
        switch (result) {
            case ACCEPTED -> taskMapper.markRequeued(id);
            case DUPLICATE -> throw new BusinessException(ErrorCode.CONFLICT, "相同任务正在处理中");
            case RATE_LIMITED -> throw new BusinessException(ErrorCode.RATE_LIMITED, "任务发起频率过高，请稍后重试");
            case UNKNOWN -> throw new BusinessException(ErrorCode.INTERNAL_ERROR,
                    "派发待确认，请回查任务状态", "ANALYSIS_DISPATCH_UNKNOWN");
            default -> throw new BusinessException(ErrorCode.INTERNAL_ERROR, "失败任务重放派发失败");
        }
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

    private String sanitizeError(String value) {
        if (value == null) return null;
        String sanitized = BEARER_SECRET.matcher(value).replaceAll("$1****");
        sanitized = NAMED_SECRET.matcher(sanitized).replaceAll("$1****");
        sanitized = PREFIXED_SECRET.matcher(sanitized).replaceAll("****");
        return truncate(sanitized, 1_000);
    }
}
