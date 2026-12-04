package com.example.server.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("failed_analysis_tasks")
public class FailedAnalysisTask {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long mediaId;
    private String action;
    private String mode;
    private String admissionId;
    private String replayAdmissionId;
    private LocalDateTime replayRequestedAt;
    private String brokerMessageId;
    private String contentHash;
    private String userGoal;
    private Integer attemptCount;
    private String errorType;
    private String errorMessage;
    private String status;
    private String notifyStatus;
    private Integer notifyAttempts;
    private LocalDateTime notifyNextAt;
    private String notifyLastError;
    private LocalDateTime notifiedAt;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    @com.fasterxml.jackson.annotation.JsonIgnore
    private Boolean deleted;
    @com.fasterxml.jackson.annotation.JsonIgnore
    private Long version;
}
