package com.example.server.service;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.example.server.dto.AgentFeedback;
import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.TaskStatus;
import com.example.server.dto.TaskStage;
import com.example.server.dto.VideoContext;
import com.example.server.dto.FixedMediaMaterials;
import com.example.server.dto.VideoEvidenceHit;
import com.example.server.dto.EvidenceSearchResult;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.service.mode.ModeRegistry;
import com.example.server.utils.AnalysisTaskKeys;
import com.example.server.utils.DeepSeekUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;

/** 视频分析的应用层入口，负责串起上下文构建、AgentLoop 和结果落库。 */
@Service
public class AiService {

    private static final Logger log = LoggerFactory.getLogger(AiService.class);
    /** 追问历史在 Redis 中的前缀。 */
    private static final String FOLLOW_UP_HISTORY_KEY_PREFIX = "followup:history:";
    /** 每个视频最多保留的追问轮数。 */
    private static final int FOLLOW_UP_HISTORY_MAX = 10;
    /** 追问历史的保留时间。 */
    private static final Duration FOLLOW_UP_HISTORY_TTL = Duration.ofDays(7);

    private final MediaFileMapper mediaFileMapper;
    private final VideoContextService videoContextService;
    private final LongVideoContextService longVideoContextService;
    private final AgentLoopService agentLoopService;
    private final AgentCheckpointService checkpointService;
    private final AgentTelemetry telemetry;
    private final MediaService mediaService;
    private final TaskEventService taskEventService;
    private final RedissonClient redissonClient;
    private final StringRedisTemplate redisTemplate;
    private final ModeRegistry modeRegistry;
    private final DeepSeekUtils deepSeekUtils;
    private final ObjectMapper objectMapper;
    private final MediaLifecycleService lifecycle;
    private final FixedMaterialStore materials;
    private final RetrievalSnapshotService retrievalSnapshots;
    private final AnalysisWorkService analysisWork;
    private final SummaryProjectionService summaries;
    @org.springframework.beans.factory.annotation.Value("${frameread.retrieval.query-ms:10000}")
    private long queryMs = 10_000;
    @org.springframework.beans.factory.annotation.Value("${frameread.retrieval.query-max-calls:6}")
    private long queryMaxCalls = 6;
    @org.springframework.beans.factory.annotation.Value("${frameread.retrieval.query-max-tokens:16000}")
    private long queryMaxTokens = 16_000;
    @org.springframework.beans.factory.annotation.Value("${agent.budget.max-estimated-cost:0}")
    private double queryMaxCost;

    @org.springframework.beans.factory.annotation.Autowired
    public AiService(MediaFileMapper mediaFileMapper,
                     VideoContextService videoContextService,
                     LongVideoContextService longVideoContextService,
                     AgentLoopService agentLoopService,
                     AgentCheckpointService checkpointService,
                     AgentTelemetry telemetry,
                     MediaService mediaService,
                     TaskEventService taskEventService,
                     RedissonClient redissonClient,
                     StringRedisTemplate redisTemplate,
                     ModeRegistry modeRegistry,
                     DeepSeekUtils deepSeekUtils,
                     ObjectMapper objectMapper,
                     MediaLifecycleService lifecycle,
                     FixedMaterialStore materials,
                     RetrievalSnapshotService retrievalSnapshots,
                     AnalysisWorkService analysisWork,
                     SummaryProjectionService summaries) {
        this.mediaFileMapper = mediaFileMapper;
        this.videoContextService = videoContextService;
        this.longVideoContextService = longVideoContextService;
        this.agentLoopService = agentLoopService;
        this.checkpointService = checkpointService;
        this.telemetry = telemetry;
        this.mediaService = mediaService;
        this.taskEventService = taskEventService;
        this.redissonClient = redissonClient;
        this.redisTemplate = redisTemplate;
        this.modeRegistry = modeRegistry;
        this.deepSeekUtils = deepSeekUtils;
        this.objectMapper = objectMapper;
        this.lifecycle = lifecycle;
        this.materials = materials;
        this.retrievalSnapshots = retrievalSnapshots;
        this.analysisWork = analysisWork;
        this.summaries = summaries;
    }

    /** 兼容 S6 过程测试中仅注入工作协调器的装配方。 */
    public AiService(MediaFileMapper mediaFileMapper,
                     VideoContextService videoContextService,
                     LongVideoContextService longVideoContextService,
                     AgentLoopService agentLoopService,
                     AgentCheckpointService checkpointService,
                     AgentTelemetry telemetry,
                     MediaService mediaService,
                     TaskEventService taskEventService,
                     RedissonClient redissonClient,
                     StringRedisTemplate redisTemplate,
                     ModeRegistry modeRegistry,
                     DeepSeekUtils deepSeekUtils,
                     ObjectMapper objectMapper,
                     MediaLifecycleService lifecycle,
                     FixedMaterialStore materials,
                     RetrievalSnapshotService retrievalSnapshots,
                     AnalysisWorkService analysisWork) {
        this(mediaFileMapper, videoContextService, longVideoContextService, agentLoopService,
                checkpointService, telemetry, mediaService, taskEventService, redissonClient,
                redisTemplate, modeRegistry, deepSeekUtils, objectMapper, lifecycle, materials,
                retrievalSnapshots, analysisWork, null);
    }

    /** 兼容现有单元测试和直接装配方，生产 Spring 使用带 AnalysisWorkService 的构造器。 */
    public AiService(MediaFileMapper mediaFileMapper,
                     VideoContextService videoContextService,
                     LongVideoContextService longVideoContextService,
                     AgentLoopService agentLoopService,
                     AgentCheckpointService checkpointService,
                     AgentTelemetry telemetry,
                     MediaService mediaService,
                     TaskEventService taskEventService,
                     RedissonClient redissonClient,
                     StringRedisTemplate redisTemplate,
                     ModeRegistry modeRegistry,
                     DeepSeekUtils deepSeekUtils,
                     ObjectMapper objectMapper,
                     MediaLifecycleService lifecycle,
                     FixedMaterialStore materials,
                     RetrievalSnapshotService retrievalSnapshots) {
        this(mediaFileMapper, videoContextService, longVideoContextService, agentLoopService,
                checkpointService, telemetry, mediaService, taskEventService, redissonClient,
                redisTemplate, modeRegistry, deepSeekUtils, objectMapper, lifecycle, materials,
                retrievalSnapshots, null, null);
    }

    /** 兼容旧调用方:未指定模式时按 GENERAL 分析。 */
    public void asyncAnalyze(Long mediaId, String userGoal) {
        asyncAnalyze(mediaId, userGoal, AnalysisMode.GENERAL);
    }

    public void asyncAnalyze(Long mediaId, String userGoal, AnalysisMode mode) {
        asyncAnalyze(mediaId, userGoal, mode, null);
    }

    public void asyncAnalyze(Long mediaId, String userGoal, AnalysisMode mode,
                             FixedMaterialStore.Execution execution) {
        MediaFile mediaFile = lifecycle.requireActive(mediaId);
        AnalysisMode resolvedMode = mode == null ? AnalysisMode.GENERAL : mode;
        boolean durableExecution = execution != null && analysisWork != null && summaries != null;
        String traceId = telemetry.start(mediaId, userGoal, resolvedMode);
        telemetry.bind(traceId);
        TaskStage currentStage = TaskStage.VIDEO_CONTEXT;
        AgentExecutionBudget.Scope executionBudget = null;

        try {
            // Checkpoint 键 = (mediaId, goalDigest(goal, mode)):不同模式的同一目标互不串键,
            // 因此这里带 mode 读取,不会误取别的模式已完成的结果。
            AgentState agentState = checkpointService.loadResult(mediaId, userGoal, resolvedMode);
            if (agentState != null && agentState.result() != null) {
                // 已完成结果的重投只发布已有成果，不再次调用模型。带执行代次的路径由
                // 消费者在 AnalysisWorkService 中先行判定，避免旧消息覆写当前受理。
                if (!durableExecution) persistResult(mediaFile, agentState, null);
                telemetry.increment(traceId, "checkpointHits", 1);
                return;
            }

            if (execution != null) executionBudget = retrievalSnapshots.executionBudget(execution);
            VideoContext videoContext = resolveContext(mediaFile, userGoal, traceId, resolvedMode, execution);
            bindExecutionInput(execution, videoContext);
            currentStage = TaskStage.RETRIEVAL;
            if (execution != null) retrievalSnapshots.prepare(mediaId, videoContext, execution);
            stageExecution(execution, TaskStage.RETRIEVAL);
            currentStage = TaskStage.AGENT_LOOP;
            stageExecution(execution, TaskStage.AGENT_LOOP);
            taskEventService.publishAnalysis(mediaId, userGoal, resolvedMode,
                    TaskStatus.of(TaskStatus.State.PROCESSING, "多模态上下文已就绪，Agent 开始分析"),
                    TaskStage.AGENT_LOOP);
            long agentStarted = System.nanoTime();
            try {
                agentState = !durableExecution
                        ? agentLoopService.run(mediaId, videoContext, modeRegistry.of(resolvedMode))
                        : agentLoopService.run(mediaId, videoContext, modeRegistry.of(resolvedMode), execution);
                telemetry.stage(traceId, TaskStage.AGENT_LOOP.name(), agentStarted, true);
            } catch (RuntimeException e) {
                telemetry.stage(traceId, TaskStage.AGENT_LOOP.name(), agentStarted, false);
                throw e;
            }
            if (!durableExecution) {
                persistResult(mediaFile, agentState, videoContext.transcriptText());
            } else {
                AgentState completedState = agentState;
                // 结果 Checkpoint 与受理完成标记在同一短事务提交；媒体 Markdown 摘要由
                // SummaryProjectionService 按媒体内序号在提交后独立应用，不能在这里绕过
                // 序号保护直接覆写 ai_summary。独立转写只填补空文本。
                analysisWork.completeWithSummary(execution, () -> {
                    if (!userGoal.trim().equals(completedState.goal())) {
                        throw new FixedMaterialStore.MaterialCoordinationException("ANALYSIS_RESULT_SCOPE_MISMATCH");
                    }
                    checkpointService.saveResult(execution, completedState, resolvedMode);
                    return summaries.recordPending(execution);
                });
                backfillTranscript(mediaFile, videoContext.transcriptText());
            }
            log.info("agent_analysis_completed traceId={} mediaId={} rounds={}",
                    traceId, mediaId, agentState.round());
        } catch (Exception e) {
            if (e instanceof AgentExecutionBudget.DeadlineExceededException deadline)
                throw new AgentLoopService.BudgetExceededException(deadline.getMessage(), deadline);
            if (e instanceof FixedMaterialStore.MaterialCoordinationException coordination) throw coordination;
            if (!durableExecution) {
                try {
                    checkpointService.saveFailure(mediaId, userGoal, resolvedMode, currentStage, e);
                } catch (RuntimeException checkpointError) {
                    e.addSuppressed(checkpointError);
                    log.error("agent_failure_checkpoint_write_failed traceId={} mediaId={}",
                            traceId, mediaId, checkpointError);
                }
            }
            log.error("agent_analysis_failed traceId={} mediaId={}", traceId, mediaId, e);
            if (e instanceof AgentLoopService.BudgetExceededException budgetExceeded) {
                throw budgetExceeded;
            }
            throw new IllegalStateException("AI analysis failed", e);
        } finally {
            if (executionBudget != null) executionBudget.close();
            telemetry.flush(traceId);
            telemetry.clear();
        }
    }

    /** 固定事实优先于兼容 context；首次构建必须持有真实消费路径发放的授权。 */
    private VideoContext resolveContext(MediaFile mediaFile,
                                        String userGoal,
                                        String traceId,
                                        AnalysisMode mode,
                                        FixedMaterialStore.Execution execution) {
        FixedMediaMaterials fixed = materials.read(mediaFile.getId());
        if (fixed != null) return fixedContext(fixed).withGoal(userGoal);
        VideoContext checkpoint = checkpointService.loadContext(mediaFile.getId());
        if (checkpoint != null) {
            telemetry.increment(traceId, "contextCheckpointHits", 1);
            return executionView(checkpoint, userGoal);
        }
        if (execution == null || !mediaFile.getId().equals(execution.mediaId())) {
            throw new SecurityException("首次构建缺少有效分析执行授权");
        }
        FixedMaterialStore.BuildClaim claim = materials.claimBuild(execution);
        // 领取与读取之间可能已有另一目标发布，必须先回查固定事实。
        fixed = materials.read(mediaFile.getId());
        if (fixed != null) return fixedContext(fixed).withGoal(userGoal);
        stageExecution(execution, TaskStage.VIDEO_CONTEXT);
        taskEventService.publishAnalysis(mediaFile.getId(), userGoal, mode,
                TaskStatus.of(TaskStatus.State.PROCESSING, "正在准备字幕、语音与关键帧材料"),
                TaskStage.VIDEO_CONTEXT);
        long started = System.nanoTime();
        try (MaterialLeaseHeartbeat lease = new MaterialLeaseHeartbeat(() -> materials.renewBuild(claim))) {
            FixedMediaMaterials candidate;
            try {
                candidate = videoContextService.prepare(mediaFile.getId(), mediaFile.getFilePath(), traceId, claim.attemptId(), () -> {
                    lease.check();
                    try { materials.renewBuild(claim); }
                    catch (FixedMaterialStore.MaterialCoordinationException lost) { throw lost; }
                    catch (RuntimeException failed) {
                        throw new FixedMaterialStore.MaterialCoordinationException("MATERIAL_WORK_AUTHORIZATION_LOST", failed);
                    }
                });
                lease.check();
            } catch (RuntimeException e) {
                // 这里只放弃尚未进入发布的候选，提交回执未知由 store 自己核对。
                try { materials.abandon(claim); }
                catch (RuntimeException cleanupError) { e.addSuppressed(cleanupError); }
                throw e;
            }
            FixedMediaMaterials adopted = materials.publish(claim, candidate);
            // 兼容 context 是可重建投影，固定真源和采用绑定已经在 store 原子提交。
            VideoContext bound = fixedContext(adopted);
            if (execution != null && analysisWork != null) {
                checkpointService.saveContext(execution, bound);
            } else {
                checkpointService.saveContext(mediaFile.getId(), bound);
            }
            stageExecution(execution, TaskStage.CONTEXT_COMPLETED);
            telemetry.stage(traceId, TaskStage.VIDEO_CONTEXT.name(), started, true);
            return bound.withGoal(userGoal);
        } catch (RuntimeException e) {
            telemetry.stage(traceId, TaskStage.VIDEO_CONTEXT.name(), started, false);
            throw e;
        }
    }

    private VideoContext executionView(VideoContext context, String goal) {
        return context.withGoal(goal);
    }

    private void bindExecutionInput(FixedMaterialStore.Execution execution, VideoContext context) {
        if (execution == null) return;
        if (analysisWork == null) {
            return;
        }
        VideoContext.MaterialBinding binding = context == null ? null : context.binding();
        String fingerprint = binding == null ? retrievalSnapshots.fingerprint(context) : binding.fingerprint();
        if (fingerprint == null || fingerprint.isBlank()) {
            throw new FixedMaterialStore.MaterialCoordinationException("EXECUTION_INPUT_UNBOUND");
        }
        analysisWork.bindInput(execution, fingerprint);
    }

    private void stageExecution(FixedMaterialStore.Execution execution, TaskStage stage) {
        if (execution != null && analysisWork != null) analysisWork.stage(execution, stage);
    }

    private VideoContext fixedContext(FixedMediaMaterials fixed) {
        var text = fixed.text();
        return fixed.context().bind(new VideoContext.MaterialBinding(fixed.fingerprint(), "media:fixed-materials",
                text == null ? "NONE" : text.kind(), text == null ? "UNKNOWN" : text.precision()));
    }

    public VideoContext requireMaterialContext(Long mediaId) {
        FixedMediaMaterials fixed = materials.read(mediaId);
        if (fixed != null) return fixedContext(fixed);
        VideoContext legacy = checkpointService.loadContext(mediaId);
        if (legacy == null) {
            MediaFile row = lifecycle.requireActive(mediaId);
            if (row.getAiSummary() != null && !row.getAiSummary().isBlank())
                throw new com.example.server.exception.BusinessException(com.example.server.common.ErrorCode.CONFLICT,
                        "原始材料不可恢复，请重新导入视频；已有报告仍可读取和导出");
            throw new VideoContextNotReadyException();
        }
        return legacy;
    }

    public String followUp(Long mediaId, String originalGoal, String question) {
        return followUp(mediaId, originalGoal, question, AnalysisMode.GENERAL);
    }

    public String followUp(Long mediaId,
                           String originalGoal,
                           String question,
                           AnalysisMode mode) {
        lifecycle.requireActive(mediaId);
        AnalysisMode resolvedMode = mode == null ? AnalysisMode.GENERAL : mode;
        VideoContext context = requireMaterialContext(mediaId);

        String traceId = telemetry.start(mediaId, question, resolvedMode);
        telemetry.bind(traceId);
        try {
            return agentLoopService.executeWithinBudget(() -> {
                AgentState previous = originalGoal == null
                        ? null : checkpointService.loadResult(mediaId, originalGoal, resolvedMode);
                String historyKey = followUpHistoryKey(mediaId, originalGoal, resolvedMode);
                List<String> history = loadFollowUpHistory(historyKey, mediaId);
                String evidenceSummary = retrieveEvidenceWithFunctionCalling(mediaId, context, question);
                String followUpGoal = contextualQuestion(originalGoal, previous, question, history, evidenceSummary);
                VideoContext followUpContext = context.withGoal(followUpGoal);
                String answer = agentLoopService.run(
                        mediaId, followUpContext, modeRegistry.of(resolvedMode)).result().toMarkdown();
                saveFollowUpHistory(historyKey, mediaId, question, answer);
                lifecycle.requireActive(mediaId);
                return answer;
            });
        } finally {
            telemetry.flush(traceId);
            telemetry.clear();
        }
    }

    public List<VideoEvidenceHit> searchEvidence(Long mediaId, String query) {
        return searchEvidenceDetailed(mediaId, query).hits();
    }

    public EvidenceSearchResult searchEvidenceDetailed(Long mediaId, String query) {
        lifecycle.requireActive(mediaId);
        VideoContext context = requireMaterialContext(mediaId);

        String traceId = telemetry.start(mediaId, query);
        telemetry.bind(traceId);
        long started = System.nanoTime();
        try (AgentExecutionBudget.Scope ignored = AgentExecutionBudget.open(
                queryMs, queryMaxCalls, queryMaxTokens, queryMaxCost, null)) {
            VideoContext searchContext = context.withGoal(query);
            EvidenceSearchResult result = longVideoContextService.searchDetailed(mediaId, searchContext);
            result = new EvidenceSearchResult(mediaService.attachEvidenceFrames(mediaId, context, result.hits()),
                    result.retrievalMode(), result.warnings());
            AgentExecutionBudget.check("证据查询返回");
            telemetry.stage(traceId, TaskStage.RETRIEVAL.name(), started, true);
            lifecycle.requireActive(mediaId);
            return result;
        } catch (AgentExecutionBudget.DeadlineExceededException deadline) {
            throw new AgentLoopService.BudgetExceededException(deadline.getMessage(), deadline);
        } catch (RuntimeException e) {
            telemetry.stage(traceId, TaskStage.RETRIEVAL.name(), started, false);
            throw e;
        } finally {
            telemetry.flush(traceId);
            telemetry.clear();
        }
    }

    /** 兼容旧调用方:未指定模式时按 GENERAL 暂存修正。 */
    public void stageRevision(AgentFeedback feedback) {
        stageRevision(feedback, AnalysisMode.GENERAL);
    }

    public void stageRevision(AgentFeedback feedback, AnalysisMode mode) {
        lifecycle.requireActive(feedback.mediaId());
        AnalysisMode resolvedMode = mode == null ? AnalysisMode.GENERAL : mode;
        AgentFeedback normalized = feedback.normalized(resolvedMode);
        checkpointService.saveFeedback(normalized);

        String goal = normalized.correctedGoal() == null || normalized.correctedGoal().isBlank()
                ? normalized.goal()
                : normalized.correctedGoal().trim();
        AgentState.AgentPlan correctedPlan = normalized.correctedTasks().isEmpty()
                ? null
                : new AgentState.AgentPlan(goal, normalized.correctedTasks());
        checkpointService.stageRevision(normalized.mediaId(), goal, resolvedMode, correctedPlan);
    }

    public String revisionGoal(AgentFeedback feedback) {
        AgentFeedback normalized = feedback.normalized();
        return normalized.correctedGoal() == null || normalized.correctedGoal().isBlank()
                ? normalized.goal()
                : normalized.correctedGoal();
    }

    public void cancelStagedRevision(Long mediaId, String goal) {
        cancelStagedRevision(mediaId, goal, AnalysisMode.GENERAL);
    }

    public void cancelStagedRevision(Long mediaId, String goal, AnalysisMode mode) {
        checkpointService.cancelStagedRevision(mediaId, goal, mode);
    }

    /** 兼容旧调用方:未指定模式时按 GENERAL 复用。 */
    public boolean reuseResult(Long mediaId, Long sourceMediaId, AgentState state) {
        return reuseResult(mediaId, sourceMediaId, state, AnalysisMode.GENERAL);
    }

    public boolean reuseResult(Long mediaId, Long sourceMediaId, AgentState state, AnalysisMode mode) {
        // S9 才允许经过固定材料验证的跨媒体复用。
        if (!java.util.Objects.equals(mediaId, sourceMediaId)) return false;
        MediaFile mediaFile = lifecycle.requireActive(mediaId);
        if (!lifecycle.isActive(sourceMediaId)) return false;

        VideoContext sourceContext = checkpointService.loadContext(sourceMediaId);
        if (sourceContext == null) return false;
        checkpointService.saveResult(mediaId, new AgentState(
                state.goal(), state.plan(), state.result(), state.critique(), state.round()), mode);
        persistResult(mediaFile, state, null);
        return true;
    }

    private String contextualQuestion(String originalGoal, AgentState previous, String question, List<String> history, String evidenceSummary) {
        StringBuilder sb = new StringBuilder("这是对同一视频的继续追问。请结合原始视频证据和已有分析回答当前问题。\n");
        if (originalGoal != null && !originalGoal.isBlank()) {
            sb.append("原始目标：").append(originalGoal).append("\n");
        }
        if (previous != null && previous.result() != null) {
            String previousResult = previous.result().toMarkdown();
            if (previousResult.length() > 4_000) previousResult = previousResult.substring(0, 4_000);
            sb.append("已有分析：").append(previousResult).append("\n");
        }
        if (history != null && !history.isEmpty()) {
            sb.append("历史对话：\n");
            for (String item : history) {
                sb.append(item).append("\n");
            }
        }
        if (evidenceSummary != null && !evidenceSummary.isBlank()) {
            sb.append("Function Calling 检索到的证据：\n").append(evidenceSummary).append("\n");
        }
        sb.append("当前追问：").append(question);
        return sb.toString();
    }

    private List<String> loadFollowUpHistory(String key, Long mediaId) {
        try {
            List<String> history = redisTemplate.opsForList().range(key, 0, FOLLOW_UP_HISTORY_MAX - 1);
            return history == null ? List.of() : history;
        } catch (Exception e) {
            log.warn("读取追问历史失败 mediaId={}", mediaId, e);
            return List.of();
        }
    }

    private void saveFollowUpHistory(String key, Long mediaId, String question, String answer) {
        lifecycle.requireActive(mediaId);
        try {
            String entry = "问：" + question + "\n答：" + answer;
            lifecycle.writeRuntimeProjection(mediaId, () -> {
                redisTemplate.opsForList().rightPush(key, entry);
                redisTemplate.opsForList().trim(key, -FOLLOW_UP_HISTORY_MAX, -1);
                redisTemplate.expire(key, FOLLOW_UP_HISTORY_TTL);
            });
        } catch (Exception e) {
            log.warn("保存追问历史失败 mediaId={}", mediaId, e);
        }
    }

    private String followUpHistoryKey(Long mediaId, String originalGoal, AnalysisMode mode) {
        String scopedGoal = originalGoal == null || originalGoal.isBlank()
                ? "__FOLLOW_UP_WITHOUT_ORIGINAL_GOAL__"
                : originalGoal;
        return FOLLOW_UP_HISTORY_KEY_PREFIX + mediaId + ":"
                + AnalysisTaskKeys.goalDigest(scopedGoal, mode);
    }

    /**
     * 轻量 Function Calling：让模型通过 searchEvidence 工具检索视频证据，
     * 再把检索结果摘要返回给上层。任何异常都不会阻断追问主流程。
     */
    private String retrieveEvidenceWithFunctionCalling(Long mediaId, VideoContext context, String question) {
        try {
            ToolSpecification searchTool = ToolSpecification.builder()
                    .name("searchEvidence")
                    .description("在视频的时间轴证据中检索与问题相关的片段，返回时间戳、语音文字和 OCR 文本。")
                    .parameters(JsonObjectSchema.builder()
                            .addStringProperty("query", "检索关键词或问题描述")
                            .required("query")
                            .build())
                    .build();

            String systemPrompt = """
                    你是视频证据检索助手。根据用户的追问，调用 searchEvidence 工具检索相关视频证据。
                    如果一次检索不够，可以多次调用。最后用简短中文总结检索到的证据要点。
                    """;
            String userPrompt = "当前追问：" + question;

            return deepSeekUtils.chatWithTools(
                    "FOLLOW_UP_RETRIEVAL",
                    systemPrompt,
                    userPrompt,
                    List.of(searchTool),
                    arguments -> {
                        String query = extractQuery(arguments);
                        VideoContext searchContext = context.withGoal(query);
                        List<VideoEvidenceHit> hits = longVideoContextService.searchEvidence(mediaId, searchContext);
                        return formatHits(hits);
                    },
                    3
            );
        } catch (AgentExecutionBudget.DeadlineExceededException e) {
            throw e;
        } catch (RuntimeException e) {
            // 删除、失权与协调失败不能伪装成“没有检索到证据”。
            RetrievalSnapshotService.rethrowTerminal(e);
            log.warn("Function Calling 检索证据失败，跳过增强检索 mediaId={}", mediaId, e);
            return "";
        } catch (Exception e) {
            log.warn("Function Calling 检索证据失败，跳过增强检索 mediaId={}", mediaId, e);
            return "";
        }
    }

    private String extractQuery(String arguments) {
        try {
            JsonNode node = objectMapper.readTree(arguments);
            JsonNode query = node.get("query");
            return query == null ? "" : query.asText();
        } catch (Exception e) {
            log.warn("解析 searchEvidence 参数失败: {}", arguments, e);
            return "";
        }
    }

    private String formatHits(List<VideoEvidenceHit> hits) {
        if (hits == null || hits.isEmpty()) {
            return "未检索到相关证据";
        }
        StringBuilder sb = new StringBuilder();
        int limit = Math.min(hits.size(), 5);
        for (int i = 0; i < limit; i++) {
            VideoEvidenceHit hit = hits.get(i);
            sb.append(i + 1).append(". [")
                    .append(hit.startMs()).append("ms-").append(hit.endMs()).append("ms] ")
                    .append(hit.snippet() == null ? "" : hit.snippet()).append("\n");
            if (hit.transcript() != null && !hit.transcript().isBlank()) {
                sb.append("语音：").append(hit.transcript()).append("\n");
            }
            if (hit.ocrTexts() != null && !hit.ocrTexts().isEmpty()) {
                sb.append("OCR：").append(String.join(" ", hit.ocrTexts())).append("\n");
            }
        }
        return sb.toString();
    }

    private void persistResult(MediaFile mediaFile, AgentState agentState, String transcript) {
        if (agentState.result() == null) throw new IllegalStateException("Agent 未生成分析结果");
        MediaFile update = new MediaFile();
        update.setId(mediaFile.getId());
        update.setAiSummary(agentState.result().toMarkdown());
        // Do not write back the stale transcript loaded before the long-running analysis.
        lifecycle.withActiveMedia(mediaFile.getId(), () -> {
            mediaFileMapper.updateById(update);
            fillEmptyTranscript(mediaFile.getId(), transcript);
            return null;
        });
        mediaService.invalidateUserList(mediaFile.getUserId());
    }

    /** 独立转写并发完成时，分析只填补空文本，不覆盖已有转写。 */
    private void backfillTranscript(MediaFile mediaFile, String transcript) {
        if (transcript == null || transcript.isBlank()) return;
        lifecycle.withActiveMedia(mediaFile.getId(), () -> {
            fillEmptyTranscript(mediaFile.getId(), transcript);
            return null;
        });
    }

    private void fillEmptyTranscript(Long mediaId, String transcript) {
        if (transcript == null || transcript.isBlank()) return;
        MediaFile transcriptUpdate = new MediaFile();
        transcriptUpdate.setTranscriptText(transcript);
        mediaFileMapper.update(transcriptUpdate, new UpdateWrapper<MediaFile>()
                .eq("id", mediaId)
                .and(query -> query.isNull("transcript_text").or().eq("transcript_text", "")));
    }
}
