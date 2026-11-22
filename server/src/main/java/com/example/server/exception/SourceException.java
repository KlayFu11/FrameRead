package com.example.server.exception;

import com.example.server.common.ErrorCode;

public class SourceException extends BusinessException {
    private final String reason;
    private final String stage;

    public SourceException(ErrorCode code, String reason, String stage, String message) {
        super(code, message);
        this.reason = reason;
        this.stage = stage;
    }

    public SourceException(ErrorCode code, String reason, String stage, String message, Throwable cause) {
        this(code, reason, stage, message);
        initCause(cause);
    }

    public String reason() { return reason; }
    public String stage() { return stage; }
}
