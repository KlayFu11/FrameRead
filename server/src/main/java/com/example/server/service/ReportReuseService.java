package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.dto.FixedMediaMaterials.InputIdentity;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.MediaFileMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;

/**
 * 跨媒体普通报告的资格核验。
 *
 * <p>候选必须来自同用户、同来源摘要、同目标、同模式，并在同一个读取快照内满足：源媒体有效、
 * 当前报告可读、完成身份存在、完成时记录的内容键与目标一致、Agent 规则版本一致、
 * 源固定材料仍等于完成时输入指纹。任何一项不满足都按未命中处理。</p>
 */
@Service
public class ReportReuseService {
    private static final Logger log = LoggerFactory.getLogger(ReportReuseService.class);

    private final ReuseCandidateService reuse;
    private final MediaFileMapper media;
    private final AnalysisWorkService work;
    private final AgentCheckpointService checkpoints;
    private final ObjectMapper json;

    public ReportReuseService(ReuseCandidateService reuse, MediaFileMapper media,
                              AnalysisWorkService work, AgentCheckpointService checkpoints, ObjectMapper json) {
        this.reuse = reuse;
        this.media = media;
        this.work = work;
        this.checkpoints = checkpoints;
        this.json = json;
    }

    @Transactional(readOnly = true)
    public ReusedReport find(MediaFile target, String goal, AnalysisMode mode,
                             String contentKey, String rulesVersion) {
        if (target == null || target.getId() == null || target.getUserId() == null
                || contentKey == null || rulesVersion == null) return null;
        // AiService 先读取媒体行再建立本次固定材料。跨媒体复用必须在独立读取事务中回读，
        // 否则首次构建后仍会拿到构建前的 MediaFile，误把已发布材料判成未知。
        MediaFile currentTarget = media.selectById(target.getId());
        if (currentTarget == null || Boolean.TRUE.equals(currentTarget.getDeleted())
                || !Objects.equals(target.getUserId(), currentTarget.getUserId())
                || blank(currentTarget.getSourceSha256())
                || blank(currentTarget.getFixedMaterialsFingerprint())) return null;
        InputIdentity targetInput = FixedMaterialReuseIdentity.readInputIdentity(currentTarget, json);
        if (targetInput == null) return null;
        List<Long> candidates = reuse.reportCandidates(currentTarget.getUserId(), goal, mode, currentTarget.getId());
        for (Long sourceId : candidates) {
            try {
                ReusedReport found = verify(sourceId, currentTarget.getUserId(), targetInput,
                        goal, mode, contentKey, rulesVersion);
                if (found != null) return found;
            } catch (RuntimeException unavailable) {
                log.warn("reuse_report_candidate_unreadable sourceId={}", sourceId, unavailable);
            }
        }
        log.debug("REUSE_REPORT_STALE goal={} mode={}", goal, mode);
        return null;
    }

    private ReusedReport verify(Long sourceId, Long userId, InputIdentity targetInput,
                                String goal, AnalysisMode mode,
                                String contentKey, String rulesVersion) {
        MediaFile source = media.selectById(sourceId);
        if (source == null || Boolean.TRUE.equals(source.getDeleted())
                || !Objects.equals(userId, source.getUserId())
                || !FixedMaterialReuseIdentity.compatibleInputs(
                        FixedMaterialReuseIdentity.readInputIdentity(source, json), targetInput)
                || blank(source.getFixedMaterialsFingerprint())) return null;
        AnalysisWorkService.Work current = work.current(sourceId, goal, mode);
        if (!qualified(current, source.getFixedMaterialsFingerprint(), contentKey, rulesVersion)) return null;
        String completionId = current.completionId;
        AgentCheckpointService.ReportView view = checkpoints.loadReportView(sourceId, goal, mode);
        if (view == null || view.report() == null || view.report().result() == null
                || !Objects.equals(completionId, view.completionId())) return null;
        AnalysisWorkService.Work confirmed = work.current(sourceId, goal, mode);
        if (confirmed == null || !Objects.equals(completionId, confirmed.completionId)) return null;
        return new ReusedReport(view.report(), sourceId);
    }

    /**
     * 资格来自报告完成时记录的事实，而不是当前工作阶段：修订排队期间旧普通报告仍可候选；
     * 修订真正应用后资格被清除，源固定材料被替换或规则改变同样失去资格。
     */
    private boolean qualified(AnalysisWorkService.Work current, String fixedFingerprint,
                              String contentKey, String rulesVersion) {
        return current != null && current.completionId != null
                && AnalysisTaskMsg.START_ANALYSIS.equals(current.resultAction)
                && Objects.equals(contentKey, current.resultContentKey)
                && Objects.equals(rulesVersion, current.resultRuleVersion)
                && Objects.equals(fixedFingerprint, current.resultFingerprint);
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    /** 源报告，供目标完成事务写入正式结果。 */
    public record ReusedReport(AgentState report, Long sourceMediaId) { }
}
