package com.example.server.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.annotation.Version;
import lombok.Data;

import java.time.LocalDateTime;

/** 一次外发模型/Embedding 调用的持久身份与结算事实。 */
@Data
@TableName("analysis_model_calls")
public class AnalysisModelCall {

    @TableId(type = IdType.AUTO)
    private Long id;
    private String callId;
    private Long mediaId;
    private String admissionId;
    private String operation;
    private String category;
    private String state;
    private Long tokens;
    private Double cost;
    private String diagnostic;
    private LocalDateTime createdAt;
    private LocalDateTime settledAt;
    private LocalDateTime updatedAt;
    @TableLogic
    private Integer deleted;
    @Version
    private Long version;
}
