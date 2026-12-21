package com.example.server.service;

import com.example.server.common.ErrorCode;
import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.ConversationTurn;
import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoEvidenceHit;
import com.example.server.exception.BusinessException;
import com.example.server.utils.AnalysisTaskKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 报告续用交互：核对报告归属与材料后执行追问。
 *
 * <p>对话写入与正式报告 Checkpoint 完全分离，写回沿用请求开始时捕获的作用域与完成身份。
 */
@Service
public class AnalysisInteractionService {

    private static final Logger log = LoggerFactory.getLogger(AnalysisInteractionService.class);
    private static final String MEDIA_SCOPE = "media";
    private static final String LEGACY_COMPLETION = "LEGACY";

    private final AiService aiService;
    private final AgentCheckpointService checkpoints;
    private final ConversationStore conversations;
    private final AgentLoopService agentLoop;
    private final LongVideoContextService retrieval;
    private final AnalysisDispatchService dispatch;
    private final AgentTelemetry telemetry;
    private final MediaLifecycleService lifecycle;

    public AnalysisInteractionService(AiService aiService,
                                      AgentCheckpointService checkpoints,
                                      ConversationStore conversations,
                                      AgentLoopService agentLoop,
                                      LongVideoContextService retrieval,
                                      AnalysisDispatchService dispatch,
                                      AgentTelemetry telemetry,
                                      MediaLifecycleService lifecycle) {
        this.aiService = aiService;
        this.checkpoints = checkpoints;
        this.conversations = conversations;
        this.agentLoop = agentLoop;
        this.retrieval = retrieval;
        this.dispatch = dispatch;
        this.telemetry = telemetry;
        this.lifecycle = lifecycle;
    }

    /**
     * 执行一次追问。报告完成身份在模型调用前核对；历史读取失败不进入模型调用。
     *
     * @return 回答与可选的“未保存”原因
     */
    public FollowUpResult followUp(Long userId,
                                   Long mediaId,
                                   String goal,
                                   AnalysisMode mode,
                                   String question,
                                   String expectedCompletionId) {
        AnalysisMode resolvedMode = mode == null ? AnalysisMode.GENERAL : mode;
        lifecycle.requireActive(mediaId);
        VideoContext context = aiService.requireInteractiveMaterialContext(mediaId);

        AgentCheckpointService.ReportView view = goal == null
                ? new AgentCheckpointService.ReportView(null, null)
                : checkpoints.loadReportView(mediaId, goal, resolvedMode);
        AgentState report = view.report();
        String completionId = view.completionId();
        if (expectedCompletionId != null && !expectedCompletionId.isBlank()
                && !expectedCompletionId.equals(completionId)) {
            throw new BusinessException(ErrorCode.CONFLICT, "报告已更新，请刷新后重试", "REPORT_CHANGED");
        }
        String scope = goal == null ? MEDIA_SCOPE : AnalysisTaskKeys.goalDigest(goal, resolvedMode);
        String group = completionId == null ? LEGACY_COMPLETION : completionId;

        List<ConversationTurn> history;
        try {
            history = conversations.load(mediaId, scope, group);
        } catch (ConversationUnavailableException unavailable) {
            log.warn("follow_up_history_unavailable mediaId={}", mediaId, unavailable);
            throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE,
                    "对话历史暂时无法读取，请稍后再试", "FOLLOW_UP_HISTORY_UNAVAILABLE");
        }
        dispatch.requireAiQuota(userId);

        String traceId = telemetry.start(mediaId, question, resolvedMode);
        telemetry.bind(traceId);
        try {
            String answer = agentLoop.executeWithinBudget(() -> {
                List<VideoEvidenceHit> evidence = retrieveEvidence(mediaId, context, question);
                String reportMarkdown = report == null || report.result() == null
                        ? null : report.result().toMarkdown();
                return agentLoop.answerFollowUp(context.withGoal(goal == null ? "" : goal),
                        reportMarkdown, history, evidence, question);
            });
            String reason = saveTurn(mediaId, scope, group, question, answer);
            lifecycle.requireActive(mediaId);
            return new FollowUpResult(answer, reason);
        } catch (AgentExecutionBudget.DeadlineExceededException deadline) {
            throw new AgentLoopService.BudgetExceededException(deadline.getMessage(), deadline);
        } finally {
            telemetry.flush(traceId);
            telemetry.clear();
        }
    }

    /** 只有成功回答才写回；未获 Redis 确认时返回原因而不是伪造保存成功。 */
    private String saveTurn(Long mediaId, String scope, String group, String question, String answer) {
        try {
            boolean written = lifecycle.tryWriteRuntimeProjection(mediaId,
                    () -> conversations.append(mediaId, scope, group, question, answer));
            return written ? null : "FOLLOW_UP_HISTORY_UNSAVED";
        } catch (RuntimeException unsaved) {
            log.warn("follow_up_history_unsaved mediaId={}", mediaId, unsaved);
            return "FOLLOW_UP_HISTORY_UNSAVED";
        }
    }

    private List<VideoEvidenceHit> retrieveEvidence(Long mediaId, VideoContext context, String question) {
        try {
            return retrieval.searchEvidence(mediaId, context.withGoal(question));
        } catch (AgentExecutionBudget.DeadlineExceededException deadline) {
            throw deadline;
        } catch (RuntimeException error) {
            RetrievalSnapshotService.rethrowTerminal(error);
            log.warn("follow_up_retrieval_degraded mediaId={}", mediaId, error);
            return List.of();
        }
    }

    /** 回答与可选原因；原因非空表示答案已生成但对话记录未确认保存。 */
    public record FollowUpResult(String answer, String reason) { }
}
