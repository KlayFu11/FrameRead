package com.example.server.dto;

import java.time.Instant;

public record TaskStatus(State state, String result, String message, TaskStage stage,
                         String dispatchDeadline, String reason, long version, String completionId,
                         String recoveryDeadline) {

    public TaskStatus(State state, String result, String message, TaskStage stage,
                      String dispatchDeadline, String reason, long version, String completionId) {
        this(state, result, message, stage, dispatchDeadline, reason, version, completionId, null);
    }

    public TaskStatus(State state, String result, String message, TaskStage stage,
                      String dispatchDeadline, String reason, long version) {
        this(state, result, message, stage, dispatchDeadline, reason, version, null, null);
    }

    public TaskStatus(State state, String result, String message) {
        this(state, result, message, null, null, null, 0, null, null);
    }

    public TaskStatus project(TaskStage stage, Long deadline, String reason, long version) {
        return project(stage, deadline, null, reason, version);
    }

    public TaskStatus project(TaskStage stage, Long deadline, Long recoveryUntil, String reason,
                              long version) {
        return new TaskStatus(state, result, message, stage,
                deadline == null ? null : Instant.ofEpochMilli(deadline).toString(), reason, version,
                completionId, recoveryUntil == null ? null : Instant.ofEpochMilli(recoveryUntil).toString());
    }

    /** 附加已提交报告的身份，只有完成状态携带。 */
    public TaskStatus withCompletionId(String reportCompletionId) {
        return new TaskStatus(state, result, message, stage, dispatchDeadline, reason, version,
                reportCompletionId, recoveryDeadline);
    }

    public enum State {
        NOT_STARTED,
        QUEUED,
        PROCESSING,
        COMPLETED,
        FAILED
    }

    public static TaskStatus of(State state, String message) {
        return new TaskStatus(state, null, message);
    }

    public static TaskStatus completed(String result) {
        return new TaskStatus(State.COMPLETED, result, "任务完成");
    }

    public static TaskStatus completed(AgentState agentState) {
        String markdown = agentState.result().toMarkdown();
        if (agentState.critique() != null && agentState.critique().passed()) {
            return completed(markdown);
        }
        String warning = "分析已完成，但部分结论未通过 Critic 校验，请结合时间戳证据人工核验。";
        return new TaskStatus(State.COMPLETED, "> **结果提示：** " + warning + "\n\n" + markdown, warning);
    }
}
