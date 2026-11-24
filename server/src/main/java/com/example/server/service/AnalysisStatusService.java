package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.TaskStage;
import com.example.server.dto.TaskStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AnalysisStatusService {

    private final AgentCheckpointService checkpointService;
    private final AnalysisWorkService workService;

    public AnalysisStatusService(AgentCheckpointService checkpointService,
                                 AnalysisWorkService workService) {
        this.checkpointService = checkpointService;
        this.workService = workService;
    }

    @Transactional(readOnly = true)
    public TaskStatus current(Long mediaId, String goal) {
        return current(mediaId, goal, AnalysisMode.GENERAL);
    }

    @Transactional(readOnly = true)
    public TaskStatus current(Long mediaId, String goal, AnalysisMode mode) {
        var work = workService.current(mediaId, goal, mode);
        if (work != null && work.active(workService.now())) {
            if (work.pending()) return TaskStatus.of(TaskStatus.State.QUEUED, "派发待确认")
                    .project(TaskStage.DISPATCH_PENDING, work.firstClaimUntil, "ANALYSIS_DISPATCH_UNKNOWN", work.version * 2);
            return TaskStatus.of(work.claimed ? TaskStatus.State.PROCESSING : TaskStatus.State.QUEUED,
                    statusMessage(work.stage)).project(work.stage,
                    work.claimed ? null : work.firstClaimUntil, null, work.version * 2);
        }
        AgentState result = checkpointService.loadResult(mediaId, goal, mode);
        long version = work == null ? 0 : work.version * 2;
        String completionId = work == null ? null : work.completionId;
        if (work != null && !work.claimed) {
            if (result != null && result.result() != null) {
                return TaskStatus.completed(result)
                        .project(TaskStage.DISPATCH_EXPIRED, null, "ANALYSIS_DISPATCH_EXPIRED", version + 1)
                        .withCompletionId(completionId);
            }
            return TaskStatus.of(TaskStatus.State.FAILED, "派发期限已过，未开始执行")
                    .project(TaskStage.DISPATCH_EXPIRED, null, "ANALYSIS_DISPATCH_EXPIRED", version + 1);
        }
        if (result != null && result.result() != null) {
            return TaskStatus.completed(result).project(TaskStage.COMPLETED, null, null, version)
                    .withCompletionId(completionId);
        }

        TaskStage stage = work == null ? checkpointService.loadStage(mediaId, goal, mode) : work.stage;
        if (stage == TaskStage.BUDGET_EXHAUSTED) {
            return TaskStatus.of(TaskStatus.State.FAILED, "Agent 已达到本次任务预算，请调整目标后重试")
                    .project(stage, null, "ANALYSIS_BUDGET_EXHAUSTED", version);
        }
        if (stage == TaskStage.FAILED || stage == TaskStage.DEAD_LETTERED) {
            return TaskStatus.of(TaskStatus.State.FAILED, "分析失败，请稍后重试").project(stage, null, null, version);
        }
        if (work != null) return TaskStatus.of(TaskStatus.State.FAILED, "分析恢复期限已过")
                .project(TaskStage.FAILED, null, "ANALYSIS_RECOVERY_EXPIRED", version + 1);
        return TaskStatus.of(TaskStatus.State.NOT_STARTED, "尚未提交分析任务");
    }

    public TaskStage stage(Long mediaId, String goal) {
        return stage(mediaId, goal, AnalysisMode.GENERAL);
    }

    public TaskStage stage(Long mediaId, String goal, AnalysisMode mode) {
        return current(mediaId, goal, mode).stage();
    }

    private String statusMessage(TaskStage stage) {
        if (stage == null || stage == TaskStage.QUEUED) return "任务已排队";
        return switch (stage) {
            case VIDEO_CONTEXT, CONTEXT_COMPLETED -> "正在解析视频语音和关键画面";
            case CHUNKS_COMPLETED -> "正在检索与目标相关的视频证据";
            case PLAN_COMPLETED -> "Planner 已完成任务拆解";
            case EXECUTOR_STARTED, EXECUTOR_COMPLETED -> "Executor 正在生成结构化产物";
            case CRITIC_STARTED -> "Critic 正在核验结论和证据";
            case CRITIC_RETRY_REQUIRED, EVIDENCE_REFRESHED -> "正在根据 Critic 反馈补充证据";
            case RETRYING -> "任务执行异常，正在自动重试";
            default -> "正在分析视频";
        };
    }
}
