package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisResult;
import com.example.server.dto.ConversationTurn;
import com.example.server.dto.TaskStatus;
import com.example.server.dto.TaskStage;
import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoEvidenceHit;
import com.example.server.service.mode.ModeProfile;
import com.example.server.utils.DeepSeekUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/** 受控 Agent 编排器：恢复状态、执行一轮分析、校验证据，再决定结束还是补跑。 */
@Service
public class AgentLoopService {

    private static final Logger log = LoggerFactory.getLogger(AgentLoopService.class);
    private static final int MAX_PLAN_TASKS = 5;
    private static final String FOLLOW_UP_SYSTEM = """
            你是长视频分析助手，回答用户对同一视频分析报告的追问。
            - 能用“视频证据”支持的说法直接陈述，并用 [分:秒] 标注时间；不得编造时间或出处。
            - 只能由已有上下文推得、但不能直接定位到视频内容的结论标为“推断”。
            - 视频之外的常识或背景只能标为“片外补充”，并说明它不是视频内容。
            - 证据不足时直接说明缺少什么，不用片外知识冒充视频事实。
            - 引用时保留证据给出的来源类型和时间精度；PLATFORM_SUBTITLE 是平台字幕，不能称为 ASR 或语音转写。
            - 用 Markdown 输出，内容精炼。
            """;

    private final DeepSeekUtils deepSeekUtils;
    private final LongVideoContextService longVideoContextService;
    private final AgentCheckpointService checkpointService;
    private final AgentTelemetry telemetry;
    private final EvidenceVerificationService evidenceVerificationService;
    private final TaskEventService taskEventService;
    private final MediaLifecycleService lifecycle;
    private final AnalysisWorkService analysisWork;
    private final int maxRounds;
    private final long maxDurationMs;
    private final long maxEstimatedTokens;
    private final double maxEstimatedCost;

    public AgentLoopService(DeepSeekUtils deepSeekUtils,
                            LongVideoContextService longVideoContextService,
                            AgentCheckpointService checkpointService,
                            AgentTelemetry telemetry,
                            EvidenceVerificationService evidenceVerificationService,
                            TaskEventService taskEventService,
                            MediaLifecycleService lifecycle,
                             AnalysisWorkService analysisWork,
                            @Value("${agent.budget.max-rounds:2}") int maxRounds,
                            @Value("${agent.budget.max-duration-ms:120000}") long maxDurationMs,
                            @Value("${agent.budget.max-estimated-tokens:50000}") long maxEstimatedTokens,
                            @Value("${agent.budget.max-estimated-cost:0}") double maxEstimatedCost) {
        this.deepSeekUtils = deepSeekUtils;
        this.longVideoContextService = longVideoContextService;
        this.checkpointService = checkpointService;
        this.telemetry = telemetry;
        this.evidenceVerificationService = evidenceVerificationService;
        this.taskEventService = taskEventService;
        this.lifecycle = lifecycle;
        this.analysisWork = analysisWork;
        if (maxRounds < 1 || maxDurationMs < 1 || maxEstimatedTokens < 1 || maxEstimatedCost < 0) {
            throw new IllegalArgumentException("Agent 终止预算配置无效");
        }
        this.maxRounds = maxRounds;
        this.maxDurationMs = maxDurationMs;
        this.maxEstimatedTokens = maxEstimatedTokens;
        this.maxEstimatedCost = maxEstimatedCost;
    }

    public AgentState run(VideoContext context) {
        return run(null, context, null);
    }

    /** 兼容旧调用方:无模式 = GENERAL(空指令 Profile)。 */
    public AgentState run(Long mediaId, VideoContext context) {
        return run(mediaId, context, null);
    }

    /**
     * 执行一轮受控 Agent 分析。{@code profile} 为空时等价于 GENERAL——三段模式指令均为空串,
     * 拼接后 prompt 与引入模式体系前完全一致,因此默认行为不变。
     */
    public AgentState run(Long mediaId, VideoContext context, ModeProfile profile) {
        return run(mediaId, context, profile, null);
    }

    /**
     * 在持久分析执行代次下运行。阶段 Checkpoint 带着 execution 校验，
     * 最终结果由 AiService 在摘要准备后调用 complete 提交。
     */
    public AgentState run(Long mediaId, VideoContext context, ModeProfile profile,
                          FixedMaterialStore.Execution execution) {
        requireActive(mediaId);
        validateContext(context);
        return executeWithinBudget(duration(execution), () -> runWithinBudget(mediaId, context, profile, execution));
    }

    /**
     * 让追问检索等 Agent 前置步骤与主循环共享同一个截止时间；嵌套调用会继承更早的 deadline。
     */
    public <T> T executeWithinBudget(Supplier<T> action) {
        return executeWithinBudget(maxDurationMs, action);
    }

    private <T> T executeWithinBudget(long durationMs, Supplier<T> action) {
        try (AgentExecutionBudget.Scope ignored = AgentExecutionBudget.open(durationMs)) {
            return action.get();
        } catch (BudgetExceededException e) {
            throw e;
        } catch (RuntimeException e) {
            AgentExecutionBudget.DeadlineExceededException deadline = findDeadline(e);
            if (deadline == null) throw e;
            telemetry.incrementCurrent("budgetTerminations", 1);
            throw new BudgetExceededException(deadline.getMessage(), e);
        }
    }

    private AgentState runWithinBudget(Long mediaId, VideoContext context, ModeProfile profile,
                                       FixedMaterialStore.Execution execution) {
        long runStartedNanos = System.nanoTime();
        int rounds = rounds(execution);
        AgentState savedState = execution != null
                ? checkpointService.loadCriticState(execution, context.userGoal(), modeOf(profile))
                : mediaId == null ? null : checkpointService.loadCriticState(mediaId, context.userGoal(), modeOf(profile));
        boolean terminalCheckpoint = savedState != null && savedState.result() != null
                && savedState.critique() != null
                && (savedState.round() >= rounds || savedState.critique().passed());
        if (terminalCheckpoint
                && isPlanValid(savedState.plan())
                && isResultValid(savedState.result(), profile)) {
            saveResult(mediaId, savedState, profile, execution);
            telemetry.incrementCurrent("terminalCheckpointHits", 1);
            return savedState;
        }
        if (terminalCheckpoint) {
            telemetry.incrementCurrent("invalidTerminalCheckpointRepairs", 1);
            savedState = new AgentState(
                    savedState.goal(), savedState.plan(), savedState.result(), savedState.critique(), 0);
        }

        VideoContext relevantContext = longVideoContextService.selectRelevant(mediaId, context);
        AgentState.AgentPlan plan = resolvePlan(mediaId, relevantContext, savedState, profile, execution);
        checkBudget(runStartedNanos, "Planner", execution);
        if (mediaId != null) {
            stage(execution, TaskStage.PLAN_COMPLETED);
            taskEventService.publishAnalysis(mediaId, relevantContext.userGoal(), modeOf(profile),
                    TaskStatus.of(TaskStatus.State.PROCESSING, "Planner 已完成任务拆解"),
                    TaskStage.PLAN_COMPLETED);
        }
        AgentState state = savedState == null
                ? new AgentState(relevantContext.userGoal(), plan, null, null, 0)
                : savedState;
        if (state.critique() != null && !state.critique().passed()) {
            relevantContext = contextForRetry(
                    mediaId, context, relevantContext, state.critique(), profile, execution);
            plan = revisePlanForRetry(mediaId, relevantContext, plan, state.critique(), profile, execution);
        }

        // Executor 草稿已经落盘时，MQ 重试直接从 Critic 接着走，避免重复生成整份产物。
        if (state.result() != null && state.critique() == null && state.round() > 0) {
            telemetry.incrementCurrent("criticCheckpointResumes", 1);
            checkBudget(runStartedNanos, "Executor Checkpoint", execution);
            state = critiqueRound(mediaId, relevantContext, plan, state.result(), state.round(), profile, execution);
            if (!state.critique().passed() && state.round() < rounds) {
                relevantContext = contextForRetry(
                        mediaId, context, relevantContext, state.critique(), profile, execution);
                plan = revisePlanForRetry(mediaId, relevantContext, plan, state.critique(), profile, execution);
            }
        }

        for (int round = state.round() + 1; round <= rounds; round++) {
            checkBudget(runStartedNanos, "Agent Round " + round, execution);
            state = executeRound(
                    mediaId, relevantContext, plan, state.critique(), round, runStartedNanos, profile, execution);
            if (state.critique().passed()) break;
            if (round < rounds) {
                relevantContext = contextForRetry(
                        mediaId, context, relevantContext, state.critique(), profile, execution);
                plan = revisePlanForRetry(mediaId, relevantContext, plan, state.critique(), profile, execution);
            }
        }
        validateResult(state.result(), profile);
        saveResult(mediaId, state, profile, execution);
        return state;
    }

    private AgentState.AgentPlan resolvePlan(Long mediaId,
                                             VideoContext context,
                                             AgentState savedState,
                                             ModeProfile profile,
                                             FixedMaterialStore.Execution execution) {
        AgentState.AgentPlan plan = execution != null
                ? checkpointService.loadPlan(execution, context.userGoal(), modeOf(profile))
                : mediaId == null ? null : checkpointService.loadPlan(mediaId, context.userGoal(), modeOf(profile));
        if (plan == null && savedState != null) plan = savedState.plan();
        boolean shouldPersist = false;
        if (plan == null) {
            requireActive(mediaId);
            plan = deepSeekUtils.plan(context, planInstruction(profile));
            shouldPersist = true;
        }
        if (!isPlanValid(plan)) {
            requireActive(mediaId);
            plan = deepSeekUtils.repairPlan(context, plan, planInstruction(profile));
            telemetry.incrementCurrent("planStructureRepairs", 1);
            shouldPersist = true;
        }
        validatePlan(plan);
        if (mediaId != null && shouldPersist) {
            savePlan(mediaId, context.userGoal(), modeOf(profile), plan, execution);
        }
        return plan;
    }

    private AgentState executeRound(Long mediaId,
                                    VideoContext context,
                                    AgentState.AgentPlan plan,
                                    AgentState.CriticResult previousCritique,
                                    int round,
                                    long runStartedNanos,
                                    ModeProfile profile,
                                    FixedMaterialStore.Execution execution) {
        stage(execution, TaskStage.EXECUTOR_STARTED);
        publishStage(mediaId, context.userGoal(), modeOf(profile),
                "Executor 正在按计划生成结构化产物", TaskStage.EXECUTOR_STARTED);
        requireActive(mediaId);
        AnalysisResult result = deepSeekUtils.execute(context, plan, previousCritique, executeInstruction(profile));
        AgentState draft = new AgentState(context.userGoal(), plan, result, null, round);
        if (mediaId != null) {
            saveExecutionState(mediaId, draft, modeOf(profile), execution);
            stage(execution, TaskStage.EXECUTOR_COMPLETED);
            publishStage(mediaId, context.userGoal(), modeOf(profile),
                    "Executor 草稿已保存，开始校验证据", TaskStage.EXECUTOR_COMPLETED);
        }
        checkBudget(runStartedNanos, "Executor", execution);
        return critiqueRound(mediaId, context, plan, result, round, profile, execution);
    }

    private AgentState critiqueRound(Long mediaId,
                                     VideoContext context,
                                     AgentState.AgentPlan plan,
                                     AnalysisResult result,
                                     int round,
                                     ModeProfile profile,
                                     FixedMaterialStore.Execution execution) {
        stage(execution, TaskStage.CRITIC_STARTED);
        publishStage(mediaId, context.userGoal(), modeOf(profile),
                "Critic 正在核验目标覆盖与时间戳证据", TaskStage.CRITIC_STARTED);
        requireActive(mediaId);
        AgentState.CriticResult critique = normalizeCritique(
                deepSeekUtils.critique(context, plan, result, criticInstruction(profile)));
        critique = enforceStructureBounds(result, critique, profile);
        critique = enforceEvidenceBounds(context, result, critique);
        telemetry.incrementCurrent("criticRounds", 1);
        if (critique.passed()) telemetry.incrementCurrent("criticPassed", 1);

        AgentState state = new AgentState(context.userGoal(), plan, result, critique, round);
        if (mediaId != null) {
            saveCriticState(mediaId, state, modeOf(profile), execution);
            String message;
            TaskStage stage;
            if (critique.passed()) {
                message = "Critic 校验通过，正在整理结构化结果";
                stage = TaskStage.CRITIC_PASSED;
            } else if (round >= rounds(execution)) {
                message = "Critic 达到最大校验轮次，正在保留警告并生成结果";
                stage = TaskStage.ANALYSIS_COMPLETED_WITH_WARNINGS;
            } else if (requiresEvidenceRefresh(critique)) {
                message = "Critic 发现证据缺口，正在定向补充证据";
                stage = TaskStage.CRITIC_RETRY_REQUIRED;
            } else {
                message = "Critic 发现目标覆盖或结构问题，正在按反馈重写";
                stage = TaskStage.CRITIC_RETRY_REQUIRED;
            }
            stage(execution, stage);
            publishStage(mediaId, context.userGoal(), modeOf(profile), message, stage);
        }
        return state;
    }

    private void validateContext(VideoContext context) {
        if (context == null || context.userGoal() == null || context.userGoal().isBlank()
                || context.segments() == null || context.segments().isEmpty()
                || context.segments().stream().anyMatch(java.util.Objects::isNull)) {
            throw new IllegalArgumentException("Agent 需要目标和至少一个视频片段");
        }
    }

    private void validatePlan(AgentState.AgentPlan plan) {
        if (!isPlanValid(plan)) {
            throw new IllegalStateException("Planner 返回了无效任务列表");
        }
    }

    private boolean isPlanValid(AgentState.AgentPlan plan) {
        return plan != null && plan.understoodGoal() != null && !plan.understoodGoal().isBlank()
                && plan.tasks() != null && !plan.tasks().isEmpty()
                && plan.tasks().size() <= MAX_PLAN_TASKS
                && plan.tasks().stream().noneMatch(
                task -> task == null || task.isBlank() || task.length() > 500);
    }

    private void validateResult(AnalysisResult result, ModeProfile profile) {
        if (!isResultValid(result, profile)) {
            throw new IllegalStateException("Executor 未生成完整结构化结果");
        }
    }

    private boolean isResultValid(AnalysisResult result, ModeProfile profile) {
        boolean commonFieldsValid = result != null
                && result.title() != null && !result.title().isBlank()
                && result.conclusions() != null && !result.conclusions().isEmpty()
                && result.evidence() != null && !result.evidence().isEmpty();
        if (!commonFieldsValid || profile == null || profile.requiredSectionKeys().isEmpty()) {
            return commonFieldsValid;
        }
        List<String> presentKeys = result.sections().stream()
                .filter(section -> section != null && section.key() != null
                        && !section.key().isBlank() && !section.items().isEmpty())
                .map(section -> section.key().trim())
                .distinct()
                .toList();
        return presentKeys.containsAll(profile.requiredSectionKeys());
    }

    private AgentState.CriticResult enforceEvidenceBounds(VideoContext context,
                                                           AnalysisResult result,
                                                           AgentState.CriticResult critique) {
        critique = normalizeCritique(critique);
        boolean hasDeclaredProblems = !critique.feedback().isEmpty()
                || !critique.missingRequirements().isEmpty()
                || !critique.unsupportedClaims().isEmpty()
                || !critique.requiredTimestamps().isEmpty();
        if (critique.passed() && hasDeclaredProblems) {
            critique = new AgentState.CriticResult(
                    false,
                    critique.feedback(),
                    critique.missingRequirements(),
                    critique.unsupportedClaims(),
                    critique.requiredTimestamps());
        }
        if (!critique.passed()
                && critique.feedback().isEmpty()
                && critique.missingRequirements().isEmpty()
                && critique.unsupportedClaims().isEmpty()
                && critique.requiredTimestamps().isEmpty()) {
            critique = new AgentState.CriticResult(
                    false,
                    List.of("重新检查目标覆盖、结构完整性和证据绑定"),
                    List.of(), List.of(), List.of());
        }
        if (result == null || result.evidence() == null || result.evidence().isEmpty()) return critique;
        List<AnalysisResult.Evidence> invalidEvidence = result.evidence().stream()
                .filter(evidence -> !evidenceVerificationService.supported(context, evidence))
                .toList();
        List<String> unsupportedClaims = result.conclusions().stream()
                .filter(claim -> result.evidence().stream().noneMatch(
                        evidence -> evidenceVerificationService.supportsClaim(context, claim, evidence)))
                .toList();
        if (invalidEvidence.isEmpty() && unsupportedClaims.isEmpty()) return critique;

        List<String> unsupported = new ArrayList<>(critique.unsupportedClaims());
        unsupportedClaims.stream()
                .filter(claim -> !unsupported.contains(claim))
                .forEach(unsupported::add);
        invalidEvidence.stream()
                .map(evidence -> "证据无法在原始 ASR/OCR 中核验: " + evidence.timestampMs())
                .forEach(unsupported::add);
        List<String> feedback = new ArrayList<>(critique.feedback());
        feedback.add("为每条结论重新检索并绑定可核验的时间戳证据");
        List<Long> requiredTimestamps = new ArrayList<>(critique.requiredTimestamps());
        invalidEvidence.stream()
                .map(AnalysisResult.Evidence::timestampMs)
                .filter(timestamp -> !requiredTimestamps.contains(timestamp))
                .forEach(requiredTimestamps::add);
        return new AgentState.CriticResult(
                false,
                feedback,
                critique.missingRequirements(),
                unsupported,
                requiredTimestamps);
    }

    private AgentState.CriticResult enforceStructureBounds(AnalysisResult result,
                                                            AgentState.CriticResult critique,
                                                            ModeProfile profile) {
        critique = normalizeCritique(critique);
        List<String> feedback = new ArrayList<>(critique.feedback());
        if (result == null || result.title() == null || result.title().isBlank()) {
            feedback.add("补充明确的产物标题");
        }
        if (result == null || result.conclusions() == null || result.conclusions().isEmpty()) {
            feedback.add("补充覆盖 Planner 任务的核心结论");
        }
        if (result == null || result.evidence() == null || result.evidence().isEmpty()) {
            feedback.add("为核心结论补充带时间戳的 ASR 或 OCR 证据");
        }
        List<String> missingSections = missingSectionKeys(result, profile);
        if (!missingSections.isEmpty()) {
            feedback.add("补充当前分析模式要求的结构化段落: " + String.join(", ", missingSections));
        }
        if (feedback.equals(critique.feedback())) return critique;
        return new AgentState.CriticResult(
                false,
                feedback,
                critique.missingRequirements(),
                critique.unsupportedClaims(),
                critique.requiredTimestamps());
    }

    private VideoContext contextForRetry(Long mediaId,
                                         VideoContext fullContext,
                                         VideoContext selectedContext,
                                         AgentState.CriticResult critique,
                                         ModeProfile profile,
                                         FixedMaterialStore.Execution execution) {
        if (!requiresEvidenceRefresh(critique)) {
            telemetry.incrementCurrent("criticRewriteOnlyRetries", 1);
            return selectedContext;
        }
        telemetry.incrementCurrent("criticEvidenceRefreshes", 1);
        VideoContext refined = longVideoContextService.refineForCritique(
                mediaId, fullContext, selectedContext, critique);
        stage(execution, TaskStage.EVIDENCE_REFRESHED);
        publishStage(mediaId, fullContext.userGoal(), modeOf(profile),
                "已按 Critic 反馈补充定向证据", TaskStage.EVIDENCE_REFRESHED);
        return refined;
    }

    private boolean requiresEvidenceRefresh(AgentState.CriticResult critique) {
        return critique != null
                && (!safeList(critique.requiredTimestamps()).isEmpty()
                || !safeList(critique.missingRequirements()).isEmpty()
                || !safeList(critique.unsupportedClaims()).isEmpty());
    }

    private AgentState.AgentPlan revisePlanForRetry(Long mediaId,
                                                    VideoContext context,
                                                    AgentState.AgentPlan currentPlan,
                                                    AgentState.CriticResult critique,
                                                    ModeProfile profile,
                                                    FixedMaterialStore.Execution execution) {
        if (critique == null || safeList(critique.missingRequirements()).isEmpty()) return currentPlan;
        requireActive(mediaId);
        try {
            AgentState.AgentPlan revisedPlan = deepSeekUtils.replan(
                    context, currentPlan, critique, planInstruction(profile));
            validatePlan(revisedPlan);
            telemetry.incrementCurrent("planRevisions", 1);
            if (mediaId != null) {
                savePlan(mediaId, context.userGoal(), modeOf(profile), revisedPlan, execution);
                stage(execution, TaskStage.PLAN_COMPLETED);
                taskEventService.publishAnalysis(mediaId, context.userGoal(), modeOf(profile),
                        TaskStatus.of(TaskStatus.State.PROCESSING, "Planner 根据 Critic 反馈补充了遗漏任务"),
                        TaskStage.PLAN_COMPLETED);
            }
            return revisedPlan;
        } catch (RuntimeException e) {
            if (findMaterialCoordination(e) != null || findDeadline(e) != null) throw e;
            requireActive(mediaId);
            telemetry.incrementCurrent("planRevisionFallbacks", 1);
            log.warn("agent_replan_failed mediaId={}, fallback to current plan", mediaId, e);
            return currentPlan;
        }
    }

    private void requireActive(Long mediaId) {
        if (mediaId != null) lifecycle.requireActive(mediaId);
    }

    private void stage(FixedMaterialStore.Execution execution, TaskStage stage) {
        if (execution != null && analysisWork != null) analysisWork.stage(execution, stage);
    }

    private void savePlan(Long mediaId, String goal, AnalysisMode mode,
                          AgentState.AgentPlan plan, FixedMaterialStore.Execution execution) {
        if (execution == null) checkpointService.savePlan(mediaId, goal, mode, plan);
        else checkpointService.savePlan(execution, goal, mode, plan);
    }

    private void saveExecutionState(Long mediaId, AgentState state, AnalysisMode mode,
                                    FixedMaterialStore.Execution execution) {
        if (execution == null) checkpointService.saveExecutionState(mediaId, state, mode);
        else checkpointService.saveExecutionState(execution, state, mode);
    }

    private void saveCriticState(Long mediaId, AgentState state, AnalysisMode mode,
                                 FixedMaterialStore.Execution execution) {
        if (execution == null) checkpointService.saveCriticState(mediaId, state, mode);
        else checkpointService.saveCriticState(execution, state, mode);
    }

    private void saveResult(Long mediaId, AgentState state, ModeProfile profile,
                            FixedMaterialStore.Execution execution) {
        if (mediaId == null || execution != null) return;
        checkpointService.saveResult(mediaId, state, modeOf(profile));
    }

    private void publishStage(Long mediaId,
                              String goal,
                              AnalysisMode mode,
                              String message,
                              TaskStage stage) {
        if (mediaId == null) return;
        taskEventService.publishAnalysis(mediaId, goal, mode,
                TaskStatus.of(TaskStatus.State.PROCESSING, message), stage);
    }

    private List<String> missingSectionKeys(AnalysisResult result, ModeProfile profile) {
        if (profile == null || profile.requiredSectionKeys().isEmpty()) return List.of();
        List<String> presentKeys = result == null || result.sections() == null
                ? List.of()
                : result.sections().stream()
                        .filter(section -> section != null
                                && section.key() != null
                                && !section.key().isBlank()
                                && section.items() != null
                                && !section.items().isEmpty())
                        .map(section -> section.key().trim())
                        .distinct()
                        .toList();
        return profile.requiredSectionKeys().stream()
                .filter(required -> !presentKeys.contains(required))
                .toList();
    }

    private long duration(FixedMaterialStore.Execution execution) {
        return execution == null || execution.policy() == null ? maxDurationMs : execution.policy().agentDurationMs();
    }

    private int rounds(FixedMaterialStore.Execution execution) {
        return execution == null || execution.policy() == null ? maxRounds : execution.policy().maxRounds();
    }

    private void checkBudget(long startedNanos, String completedStage, FixedMaterialStore.Execution execution) {
        AgentExecutionBudget.check(completedStage);
        var policy = execution == null ? null : execution.policy();
        long timeLimit = duration(execution);
        long tokenLimit = policy == null ? maxEstimatedTokens : policy.maxTokens();
        double costLimit = policy == null ? maxEstimatedCost : policy.maxCost();
        long elapsedMs = (System.nanoTime() - startedNanos) / 1_000_000;
        AgentTelemetry.BudgetUsage usage = telemetry.currentUsage();
        String reason = null;
        if (elapsedMs > timeLimit) {
            reason = "Agent 超过最大执行时长 " + timeLimit + "ms";
        } else if (usage.estimatedTokens() > tokenLimit) {
            reason = "Agent 超过最大 Token 预算 " + tokenLimit;
        } else if (costLimit > 0 && usage.estimatedCost() > costLimit) {
            reason = "Agent 超过最大成本预算 " + costLimit;
        }
        if (reason == null) return;
        telemetry.incrementCurrent("budgetTerminations", 1);
        throw new BudgetExceededException(completedStage + " 后终止：" + reason);
    }

    /**
     * 追问的独立 Agent 入口：使用已核实的上下文与同源检索证据回答，不产出正式报告结构。
     * 调用方负责材料预检、对话归属与预算范围。
     */
    public String answerFollowUp(VideoContext context,
                                 String reportMarkdown,
                                 List<ConversationTurn> history,
                                 List<VideoEvidenceHit> evidence,
                                 String question) {
        StringBuilder prompt = new StringBuilder("视频原始目标：").append(context.userGoal()).append("\n\n");
        if (reportMarkdown != null && !reportMarkdown.isBlank()) {
            prompt.append("已有正式报告（只读参考，不代表新证据）：\n")
                    .append(reportMarkdown.length() > 6_000
                            ? reportMarkdown.substring(0, 6_000) + "\n（后文已截断）" : reportMarkdown)
                    .append("\n\n");
        }
        if (history != null && !history.isEmpty()) {
            prompt.append("最近对话：\n");
            for (ConversationTurn turn : history) {
                prompt.append("问：").append(turn.question()).append("\n答：").append(turn.answer()).append("\n");
            }
            prompt.append('\n');
        }
        prompt.append("同源检索证据：\n").append(followUpEvidence(evidence)).append('\n');
        prompt.append("当前追问：").append(question);
        return deepSeekUtils.answer("FOLLOW_UP", FOLLOW_UP_SYSTEM, prompt.toString());
    }

    private String followUpEvidence(List<VideoEvidenceHit> evidence) {
        if (evidence == null || evidence.isEmpty()) return "未检索到与问题直接相关的视频证据。";
        StringBuilder result = new StringBuilder();
        for (int index = 0; index < Math.min(evidence.size(), 5); index++) {
            VideoEvidenceHit hit = evidence.get(index);
            result.append(index + 1).append(". [").append(followUpTime(hit.startMs()))
                    .append('-').append(followUpTime(hit.endMs())).append("] ")
                    .append("source=").append(hit.source()).append(" precision=").append(hit.precision()).append(' ')
                    .append(hit.snippet() == null ? "" : hit.snippet()).append('\n');
            if (hit.transcript() != null && !hit.transcript().isBlank()) {
                result.append("   文本：").append(hit.transcript()).append('\n');
            }
            if (hit.ocrTexts() != null && !hit.ocrTexts().isEmpty()) {
                result.append("   画面：").append(String.join(" ", hit.ocrTexts())).append('\n');
            }
        }
        return result.toString();
    }

    private static String followUpTime(long timestampMs) {
        long seconds = Math.max(0, timestampMs) / 1000;
        return String.format("%02d:%02d", seconds / 60, seconds % 60);
    }

    public static class BudgetExceededException extends IllegalStateException {
        public BudgetExceededException(String message) {
            super(message);
        }

        public BudgetExceededException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private AgentExecutionBudget.DeadlineExceededException findDeadline(Throwable error) {
        Throwable current = error;
        for (int depth = 0; current != null && depth < 16; depth++) {
            if (current instanceof AgentExecutionBudget.DeadlineExceededException deadline) {
                return deadline;
            }
            if (current.getCause() == current) break;
            current = current.getCause();
        }
        return null;
    }

    private FixedMaterialStore.MaterialCoordinationException findMaterialCoordination(Throwable error) {
        Throwable current = error;
        for (int depth = 0; current != null && depth < 16; depth++) {
            if (current instanceof FixedMaterialStore.MaterialCoordinationException coordination) {
                return coordination;
            }
            if (current.getCause() == current) break;
            current = current.getCause();
        }
        return null;
    }

    private AgentState.CriticResult normalizeCritique(AgentState.CriticResult critique) {
        if (critique == null) {
            return new AgentState.CriticResult(
                    false, List.of("Critic 未返回有效结果"),
                    List.of(), List.of(), List.of());
        }
        return new AgentState.CriticResult(
                critique.passed(),
                safeList(critique.feedback()),
                safeList(critique.missingRequirements()),
                safeList(critique.unsupportedClaims()),
                safeList(critique.requiredTimestamps()));
    }

    private <T> List<T> safeList(List<T> values) {
        return values == null ? List.of() : values;
    }

    // profile 为空(GENERAL)时返回空指令/GENERAL 模式,使 prompt 与 checkpoint 键都与引入模式前一致。
    private static AnalysisMode modeOf(ModeProfile profile) {
        return profile == null ? AnalysisMode.GENERAL : profile.mode();
    }

    private static String planInstruction(ModeProfile profile) {
        return profile == null ? "" : profile.planInstruction();
    }

    private static String executeInstruction(ModeProfile profile) {
        return profile == null ? "" : profile.executeInstruction();
    }

    private static String criticInstruction(ModeProfile profile) {
        return profile == null ? "" : profile.criticInstruction();
    }
}
