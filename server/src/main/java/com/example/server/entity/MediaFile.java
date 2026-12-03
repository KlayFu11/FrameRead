package com.example.server.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;
import java.time.LocalDateTime;

@Data
@TableName("media_files")
public class MediaFile {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;

    private String filename;
    private String status;
    private String filePath;
    private String contentHash;
    @JsonIgnore
    private String sourceType;
    @JsonIgnore
    private String sourceIdentity;
    @JsonIgnore
    private String sourceSha256;
    @JsonIgnore
    private String uploadId;
    @JsonIgnore
    private Integer uploadTotalChunks;

    private String aiSummary;
    /** 媒体内单调摘要候选序号。内部投影字段，不对外序列化。 */
    @JsonIgnore
    private Long analysisSummarySequence;
    /** 已应用到 ai_summary 的候选序号。 */
    @JsonIgnore
    private Long analysisSummaryAppliedSequence;
    /** 待同步候选序号。 */
    @JsonIgnore
    private Long analysisSummaryPendingSequence;
    /** 待同步 Markdown 候选。结果 Checkpoint 提交后独立写入 ai_summary。 */
    @JsonIgnore
    private String analysisSummaryPendingPayload;
    /** 待同步候选所属作用域。 */
    @JsonIgnore
    private String analysisSummaryPendingScope;
    @JsonIgnore
    private LocalDateTime analysisSummaryNextAttemptAt;
    @JsonIgnore
    private Integer analysisSummaryAttempts;
    @JsonIgnore
    private String analysisSummaryLastError;
    private String transcriptText;
    private String coverUrl;

    private LocalDateTime uploadTime;
    @JsonIgnore
    private LocalDateTime createdAt;
    @JsonIgnore
    private LocalDateTime updatedAt;

    @TableLogic
    @JsonIgnore
    private Boolean deleted;
    @JsonIgnore
    private LocalDateTime deletedAt;
    @JsonIgnore
    private String cleanupManifest;
    @JsonIgnore
    private String cleanupStatus;
    @JsonIgnore
    private LocalDateTime cleanupNextAt;
    @JsonIgnore
    private Long lifecycleVersion;
    @JsonIgnore
    private String fixedMaterialsFingerprint;
    @JsonIgnore
    private String fixedMaterialsAttemptId;
    @JsonIgnore
    private String fixedMaterialsAdoption;
    @JsonIgnore
    private LocalDateTime fixedMaterialsAt;
}
