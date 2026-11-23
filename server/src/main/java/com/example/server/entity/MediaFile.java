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
    private String transcriptText;
    private String coverUrl;

    private LocalDateTime uploadTime;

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
