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
import com.example.server.exception.BusinessException;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.service.mode.ModeRegistry;
import com.example.server.utils.MinioUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;

/** 视频分析的应用层入口，负责串起上下文构建、AgentLoop 和结果落库。 */
@Service
public class AiService {

    private static final Logger log = LoggerFactory.getLogger(AiService.class);
    /** 固定材料读取阶段中属于依赖/设施故障的稳定阶段名；其余阶段按确认缺失或损坏处理。 */
    private static final java.util.Set<String> TRANSIENT_MATERIAL_STAGES = java.util.Set.of(
            "MATERIAL_MANIFEST_READ_FAILED", "MATERIAL_SNAPSHOT_READ_FAILED", "MATERIAL_FRAME_READ_FAILED");

    private final MediaFileMapper mediaFileMapper;
    private final VideoContextService videoContextService;
    private final LongVideoContextService longVideoContextService;
    private final AgentLoopService agentLoopService;
    private final AgentCheckpointService checkpointService;
    private final AgentTelemetry telemetry;
    private final MediaService mediaService;
    private final TaskEventService taskEventService;
    private final ModeRegistry modeRegistry;
    private final MediaLifecycleService lifecycle;
    private final FixedMaterialStore materials;
    private final RetrievalSnapshotService retrievalSnapshots;
    private final AnalysisWorkService analysisWork;
    private final SummaryProjectionService summaries;
    private ReportReuseService reportReuse;
    private ReuseCandidateService reuseCandidates;

    /** 跨媒体复用是可选能力；既有测试装配不设置时只执行本媒体流程。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setReuseServices(ReportReuseService reportReuse, ReuseCandidateService reuseCandidates) {
        this.reportReuse = reportReuse;
        this.reuseCandidates = reuseCandidates;
    }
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
                     ModeRegistry modeRegistry,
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
        this.modeRegistry = modeRegistry;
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
                     ModeRegistry modeRegistry,
                     MediaLifecycleService lifecycle,
                     FixedMaterialStore materials,
                     RetrievalSnapshotService retrievalSnapshots,
                     AnalysisWorkService analysisWork) {
        this(mediaFileMapper, videoContextService, longVideoContextService, agentLoopService,
                checkpointService, telemetry, mediaService, taskEventService, modeRegistry, lifecycle,
                materials, retrievalSnapshots, analysisWork, null);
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
                     ModeRegistry modeRegistry,
                     MediaLifecycleService lifecycle,
                     FixedMaterialStore materials,
                     RetrievalSnapshotService retrievalSnapshots) {
        this(mediaFileMapper, videoContextService, longVideoContextService, agentLoopService,
                checkpointService, telemetry, mediaService, taskEventService, modeRegistry, lifecycle,
                materials, retrievalSnapshots, null, null);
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
            ResolvedMaterial resolved = resolveContext(mediaFile, userGoal, traceId, resolvedMode, execution);
            VideoContext videoContext = resolved.context();
            bindExecutionInput(execution, videoContext);
            if (durableExecution && tryReportReuse(execution, mediaFile, resolved, userGoal, resolvedMode, traceId)) {
                log.info("agent_analysis_reused traceId={} mediaId={} goal={}", traceId, mediaId, userGoal);
                return;
            }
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
                analysisWork.completeWithSummary(execution, modeRegistry.rulesVersion(), resolved.contentKey(), () -> {
                    if (!userGoal.trim().equals(completedState.goal())) {
                        throw new FixedMaterialStore.MaterialCoordinationException("ANALYSIS_RESULT_SCOPE_MISMATCH");
                    }
                    checkpointService.saveResult(execution, completedState, resolvedMode);
                    return summaries.recordPending(execution);
                });
                backfillTranscript(mediaFile, videoContext.transcriptText());
                registerReportCandidate(mediaFile, userGoal, resolvedMode);
            }
            log.info("agent_analysis_completed traceId={} mediaId={} rounds={}",
                    traceId, mediaId, agentState.round());
        } catch (Exception e) {
            if (e instanceof AgentExecutionBudget.DeadlineExceededException deadline)
                throw new AgentLoopService.BudgetExceededException(deadline.getMessage(), deadline);
            FixedMaterialStore.MaterialCoordinationException coordination = findMaterialCoordination(e);
            if (coordination != null) throw coordination;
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
    private ResolvedMaterial resolveContext(MediaFile mediaFile,
                                            String userGoal,
                                            String traceId,
                                            AnalysisMode mode,
                                            FixedMaterialStore.Execution execution) {
        FixedMediaMaterials fixed = materials.read(mediaFile.getId());
        if (fixed != null) return new ResolvedMaterial(fixedContext(fixed).withGoal(userGoal),
                FixedMaterialReuseIdentity.contentKey(fixed));
        VideoContext checkpoint = checkpointService.loadContext(mediaFile.getId());
        if (checkpoint != null) {
            telemetry.increment(traceId, "contextCheckpointHits", 1);
            return new ResolvedMaterial(executionView(checkpoint, userGoal), null);
        }
        if (execution == null || !mediaFile.getId().equals(execution.mediaId())) {
            throw new SecurityException("首次构建缺少有效分析执行授权");
        }
        FixedMaterialStore.BuildClaim claim = materials.claimBuild(execution);
        // 领取与读取之间可能已有另一目标发布，必须先回查固定事实。
        fixed = materials.read(mediaFile.getId());
        if (fixed != null) return new ResolvedMaterial(fixedContext(fixed).withGoal(userGoal),
                FixedMaterialReuseIdentity.contentKey(fixed));
        stageExecution(execution, TaskStage.VIDEO_CONTEXT);
        taskEventService.publishAnalysis(mediaFile.getId(), userGoal, mode,
                TaskStatus.of(TaskStatus.State.PROCESSING, "正在准备字幕、语音与关键帧材料"),
                TaskStage.VIDEO_CONTEXT);
        long started = System.nanoTime();
        try (MaterialLeaseHeartbeat lease = new MaterialLeaseHeartbeat(() -> materials.renewBuild(claim))) {
            FixedMediaMaterials candidate;
            try {
                candidate = videoContextService.prepare(mediaFile.getId(), mediaFile.getFilePath(), traceId,
                        claim.attemptId(), () -> {
                    lease.check();
                    try { materials.renewBuild(claim); }
                    catch (FixedMaterialStore.MaterialCoordinationException lost) { throw lost; }
                    catch (RuntimeException failed) {
                        throw new FixedMaterialStore.MaterialCoordinationException("MATERIAL_WORK_AUTHORIZATION_LOST", failed);
                    }
                }, claim);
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
            return new ResolvedMaterial(bound.withGoal(userGoal), FixedMaterialReuseIdentity.contentKey(adopted));
        } catch (RuntimeException e) {
            telemetry.stage(traceId, TaskStage.VIDEO_CONTEXT.name(), started, false);
            throw e;
        }
    }

    private VideoContext executionView(VideoContext context, String goal) {
        return context.withGoal(goal);
    }

    /**
     * 普通受理在派生准备前决定路径并持久保存。本媒体结果已在上游优先读取；这里只处理
     * 跨媒体普通报告候选，显式修订和管理员重放按原动作恢复，不参与命中。
     */
    private boolean tryReportReuse(FixedMaterialStore.Execution execution, MediaFile mediaFile,
                                   ResolvedMaterial resolved, String goal, AnalysisMode mode, String traceId) {
        if (execution == null || reportReuse == null || analysisWork == null || modeRegistry == null) return false;
        AnalysisWorkService.Work current = analysisWork.current(mediaFile.getId(), goal, mode);
        if (current == null || !com.example.server.dto.AnalysisTaskMsg.START_ANALYSIS.equals(current.action)
                || current.failedTaskId != null) return false;
        String route = analysisWork.route(execution);
        if (AnalysisWorkService.ROUTE_LOCAL.equals(route)) return false;
        String contentKey = resolved.contentKey();
        if (contentKey == null) {
            analysisWork.markRoute(execution, AnalysisWorkService.ROUTE_LOCAL);
            return false;
        }
        ReportReuseService.ReusedReport hit = reportReuse.find(mediaFile, goal, mode, contentKey,
                modeRegistry.rulesVersion());
        if (hit == null) {
            if (route == null || AnalysisWorkService.ROUTE_REPORT_REUSE.equals(route)) {
                // 报告提交失败后候选可能已失效。把降级路径持久化，避免同一受理下一次
                // 重投再次尝试不可用候选，或在路由字段中留下与实际本地分析不一致的事实。
                analysisWork.markRoute(execution, AnalysisWorkService.ROUTE_LOCAL);
            }
            return false;
        }
        analysisWork.markRoute(execution, AnalysisWorkService.ROUTE_REPORT_REUSE);
        AgentState source = hit.report();
        AgentState target = new AgentState(goal, source.plan(), source.result(), source.critique(), source.round());
        analysisWork.completeWithSummary(execution, modeRegistry.rulesVersion(), contentKey, () -> {
            checkpointService.saveResult(execution, target, mode);
            return summaries.recordPending(execution);
        });
        registerReportCandidate(mediaFile, goal, mode);
        telemetry.increment(traceId, "reportReuseHits", 1);
        log.info("analysis_report_reused mediaId={} sourceMediaId={}", mediaFile.getId(), hit.sourceMediaId());
        return true;
    }

    private void registerReportCandidate(MediaFile mediaFile, String goal, AnalysisMode mode) {
        if (reuseCandidates == null) return;
        try {
            reuseCandidates.registerReport(mediaFile.getUserId(), goal, mode, mediaFile.getId());
        } catch (RuntimeException unavailable) {
            log.warn("report_reuse_candidate_register_skipped mediaId={}", mediaFile.getId(), unavailable);
        }
    }

    private record ResolvedMaterial(VideoContext context, String contentKey) { }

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

    /**
     * 只读材料预检并返回执行视图。已发布固定材料或旧 context 可用为就绪；
     * 明确缺失返回重新导入提示，依赖故障返回暂不可用，二者不伪装成同一种失败。
     */
    public VideoContext requireMaterialContext(Long mediaId) {
        return requireMaterialContext(mediaId, true);
    }

    /** 交互式只读预检：核验材料清单与上下文，跳过无关关键帧全量下载哈希。 */
    public VideoContext requireInteractiveMaterialContext(Long mediaId) {
        return requireMaterialContext(mediaId, false);
    }

    /** 读取单张证据帧时仅核验材料清单与上下文，避免每次看图全量重算所有关键帧摘要。 */
    public VideoContext requireMaterialContextForFrame(Long mediaId) {
        return requireInteractiveMaterialContext(mediaId);
    }

    private VideoContext requireMaterialContext(Long mediaId, boolean verifyAllFrames) {
        FixedMediaMaterials fixed;
        try {
            fixed = verifyAllFrames ? materials.read(mediaId) : materials.readWithoutFrameAudit(mediaId);
        } catch (com.example.server.exception.BusinessException confirmed) {
            if (transientMaterialFailure(confirmed)) throw materialCheckUnavailable(mediaId, confirmed);
            throw materialsMissing(mediaId);
        } catch (RuntimeException unavailable) {
            throw materialCheckUnavailable(mediaId, unavailable);
        }
        if (fixed != null) return fixedContext(fixed);
        VideoContext legacy;
        try {
            legacy = checkpointService.loadContext(mediaId);
        } catch (RuntimeException unavailable) {
            throw materialCheckUnavailable(mediaId, unavailable);
        }
        if (legacy == null) throw materialsMissing(mediaId);
        return legacy;
    }

    private FixedMaterialStore.MaterialCoordinationException findMaterialCoordination(Throwable error) {
        for (int depth = 0; error != null && depth < 16; depth++, error = error.getCause()) {
            if (error instanceof FixedMaterialStore.MaterialCoordinationException coordination) {
                return coordination;
            }
            if (error.getCause() == error) break;
        }
        return null;
    }

    /**
     * 固定材料读取失败时区分“确认缺失/损坏”和“暂时无法核实”。
     * 存储层把两类都包成 {@code SOURCE_MATERIALS_UNAVAILABLE}，真实阶段保留在 cause 中。
     */
    private boolean transientMaterialFailure(BusinessException failure) {
        for (Throwable current = failure.getCause(); current != null; current = current.getCause()) {
            // 对象存储已确认主快照或关键帧缺失，重试无法恢复原材料。
            String stage = current.getMessage();
            if (("MATERIAL_FRAME_READ_FAILED".equals(stage) || "MATERIAL_SNAPSHOT_READ_FAILED".equals(stage))
                    && MinioUtils.isMissingObjectFailure(current)) return false;
            if (stage != null && TRANSIENT_MATERIAL_STAGES.contains(stage)) return true;
            if (current.getCause() == current) break;
        }
        return false;
    }

    private RuntimeException materialCheckUnavailable(Long mediaId, Throwable cause) {
        log.warn("material_precheck_unavailable mediaId={}", mediaId, cause);
        return new com.example.server.exception.BusinessException(
                com.example.server.common.ErrorCode.SERVICE_UNAVAILABLE,
                "视频材料暂时无法核对，请稍后再试", "MATERIAL_CHECK_UNAVAILABLE");
    }

    private RuntimeException materialsMissing(Long mediaId) {
        MediaFile row = lifecycle.requireActive(mediaId);
        if (row.getAiSummary() != null && !row.getAiSummary().isBlank()) {
            return new com.example.server.exception.BusinessException(
                    com.example.server.common.ErrorCode.CONFLICT,
                    "原始材料不可恢复，请重新导入视频；已有报告仍可读取和导出",
                    "SOURCE_CONTEXT_UNAVAILABLE");
        }
        return new VideoContextNotReadyException();
    }

    public List<VideoEvidenceHit> searchEvidence(Long mediaId, String query) {
        return searchEvidenceDetailed(mediaId, query).hits();
    }

    public List<VideoEvidenceHit> searchEvidence(Long mediaId, String query, VideoContext context) {
        return searchEvidenceDetailed(mediaId, query, context).hits();
    }

    public EvidenceSearchResult searchEvidenceDetailed(Long mediaId, String query) {
        return searchEvidenceDetailed(mediaId, query, null);
    }

    public EvidenceSearchResult searchEvidenceDetailed(Long mediaId, String query, VideoContext context) {
        lifecycle.requireActive(mediaId);
        VideoContext resolvedContext = context != null ? context : requireInteractiveMaterialContext(mediaId);

        String traceId = telemetry.start(mediaId, query);
        telemetry.bind(traceId);
        long started = System.nanoTime();
        try (AgentExecutionBudget.Scope ignored = AgentExecutionBudget.open(
                queryMs, queryMaxCalls, queryMaxTokens, queryMaxCost, null)) {
            VideoContext searchContext = resolvedContext.withGoal(query);
            EvidenceSearchResult result = longVideoContextService.searchDetailed(mediaId, searchContext);
            result = new EvidenceSearchResult(mediaService.attachEvidenceFrames(mediaId, resolvedContext, result.hits()),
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
        stageRevision(feedback, mode, null);
    }

    /**
     * 在受理事务内暂存修订：绑定受理 ID、原作用域与有效修订作用域。
     *
     * <p>修订反馈投影失败只记录诊断，不影响已经提交的受理与计划事实。
     */
    public void stageRevision(AgentFeedback feedback, AnalysisMode mode, String admissionId) {
        lifecycle.requireActive(feedback.mediaId());
        AnalysisMode resolvedMode = mode == null ? AnalysisMode.GENERAL : mode;
        AnalysisMode originalMode = feedback.originalMode(resolvedMode);
        AgentFeedback normalized = feedback.normalized(resolvedMode);
        // 受理事务内只登记提交后投影；投影失败保留诊断，不影响已提交的受理与计划事实。
        checkpointService.saveFeedback(normalized);

        String goal = normalized.correctedGoal() == null || normalized.correctedGoal().isBlank()
                ? normalized.goal()
                : normalized.correctedGoal().trim();
        AgentState.AgentPlan correctedPlan = normalized.correctedTasks().isEmpty()
                ? null
                : new AgentState.AgentPlan(goal, normalized.correctedTasks());
        checkpointService.stageRevision(normalized.mediaId(), goal, resolvedMode, correctedPlan,
                admissionId, normalized.goal(), originalMode);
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
