package com.example.server.dto;

public record TaskEvent(TaskStatus.State state, String result, String message, TaskStage stage,
                        String dispatchDeadline, String reason, long version) {

    public TaskEvent(TaskStatus.State state, String result, String message, TaskStage stage) {
        this(state, result, message, stage, null, null, 0);
    }

    public static TaskEvent of(TaskStatus status, TaskStage stage) {
        return new TaskEvent(status.state(), status.result(), status.message(),
                status.stage() == null ? stage : status.stage(), status.dispatchDeadline(), status.reason(), status.version());
    }

    public boolean terminal() {
        return state == TaskStatus.State.COMPLETED || state == TaskStatus.State.FAILED;
    }
}
