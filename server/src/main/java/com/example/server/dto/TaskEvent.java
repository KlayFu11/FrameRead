package com.example.server.dto;

public record TaskEvent(TaskStatus.State state, String result, String message, TaskStage stage,
                        String dispatchDeadline, String reason, long version, String completionId) {

    public TaskEvent(TaskStatus.State state, String result, String message, TaskStage stage) {
        this(state, result, message, stage, null, null, 0, null);
    }

    public static TaskEvent of(TaskStatus status, TaskStage stage) {
        return new TaskEvent(status.state(), status.result(), status.message(),
                status.stage() == null ? stage : status.stage(), status.dispatchDeadline(),
                status.reason(), status.version(), status.completionId());
    }

    public boolean terminal() {
        return state == TaskStatus.State.COMPLETED || state == TaskStatus.State.FAILED;
    }
}
