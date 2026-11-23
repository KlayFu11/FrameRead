package com.example.server.consumer;

import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.dto.AgentState;
import com.example.server.dto.TaskStatus;
import com.example.server.dto.TaskStage;
import com.example.server.service.AiService;
import com.example.server.service.AgentCheckpointService;
import com.example.server.service.AgentLoopService;
import com.example.server.service.FailedAnalysisTaskService;
import com.example.server.service.MediaService;
import com.example.server.service.MediaLifecycleService;
import com.example.server.service.TaskEventService;
import com.example.server.service.FixedMaterialStore;
import com.example.server.service.MaterialLeaseHeartbeat;
import com.example.server.utils.AnalysisTaskKeys;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.NoSuchElementException;
import java.util.concurrent.TimeUnit;

@Component
@RocketMQMessageListener(
        topic = "${rocketmq.topic.video-analysis:video-analysis-topic}",
        consumerGroup = "${rocketmq.consumer.group:video-analysis-group}",
        // 协调争用不消耗内容失败次数，Broker 必须另留重投空间。默认延时阶梯下
        // 32 次覆盖六小时恢复窗口；每次领取仍以 MySQL 的持久截止时间为准。
        // 普通处理失败由应用的三次上限提前收敛，不能让长材料构建耗尽协调消息。
        maxReconsumeTimes = 32)
public class VideoAnalysisConsumer implements RocketMQListener<AnalysisTaskMsg> {

    private static final Logger log = LoggerFactory.getLogger(VideoAnalysisConsumer.class);
    /** 实际内容处理失败上限，独立于 Broker 的协调重投预算。 */
    private static final int MAX_DELIVERY_ATTEMPTS = 3;
    private static final Duration ACTIVE_TTL = Duration.ofHours(6);
    /** cause 链遍历深度上限，防御异常自引用导致的死循环。 */
    private static final int MAX_CAUSE_DEPTH = 16;

    private final AiService aiService;
    private final RedissonClient redissonClient;
    private final StringRedisTemplate redisTemplate;
    private final AgentCheckpointService checkpointService;
    private final RocketMQTemplate rocketMQTemplate;
    private final FailedAnalysisTaskService failedTaskService;
    private final MediaService mediaService;
    private final TaskEventService taskEventService;
    private final String deadLetterTopic;
    private final MediaLifecycleService lifecycle;
    private final FixedMaterialStore materials;

    public VideoAnalysisConsumer(AiService aiService,
                                 RedissonClient redissonClient,
                                 StringRedisTemplate redisTemplate,
                                 AgentCheckpointService checkpointService,
                                 RocketMQTemplate rocketMQTemplate,
                                 FailedAnalysisTaskService failedTaskService,
                                 MediaService mediaService,
                                 TaskEventService taskEventService,
                                 MediaLifecycleService lifecycle,
                                 FixedMaterialStore materials,
                                 @Value("${rocketmq.topic.video-analysis-dead:video-analysis-dead-topic}")
                                 String deadLetterTopic) {
        this.aiService = aiService;
        this.redissonClient = redissonClient;
        this.redisTemplate = redisTemplate;
        this.checkpointService = checkpointService;
        this.rocketMQTemplate = rocketMQTemplate;
        this.failedTaskService = failedTaskService;
        this.mediaService = mediaService;
        this.taskEventService = taskEventService;
        this.lifecycle = lifecycle;
        this.materials = materials;
        this.deadLetterTopic = deadLetterTopic;
    }

    @Override
    public void onMessage(AnalysisTaskMsg msg) {
        String rejection = rejectionReason(msg);
        if (rejection != null) {
            discardPoisonMessage(msg, rejection);
            return;
        }
        Long mediaId = msg.getMediaId();
        // 任务身份带上模式:与投递方(AnalysisDispatchService)和 checkpoint 保持同一套键,
        // 否则同一目标不同模式会互相串键。
        AnalysisMode mode = AnalysisMode.fromNullable(msg.getMode());
        String goalDigest = AnalysisTaskKeys.goalDigest(msg.getUserGoal(), mode);
        String taskScope = AnalysisTaskKeys.mediaScope(mediaId);
        String lockKey = AnalysisTaskKeys.lock(taskScope, goalDigest);
        String activeKey = AnalysisTaskKeys.active(taskScope, goalDigest);
        String completedKey = AnalysisTaskKeys.completed(taskScope, goalDigest);
        String attemptsKey = AnalysisTaskKeys.attempts(taskScope, goalDigest);
        RLock lock = redissonClient.getLock(lockKey);
        boolean acquired = false;
        boolean retrying = false;
        boolean finishedAdmission = false;
        FixedMaterialStore.Execution execution = null;
        MaterialLeaseHeartbeat heartbeat = null;
        long attempt = 0;
        try {
            acquired = lock.tryLock(0, 120, TimeUnit.SECONDS);
            if (!acquired) {
                retrying = true;
                throw new FixedMaterialStore.MaterialCoordinationException("目标执行正在处理，等待消息队列重投");
            }
            if (!mediaService.exists(mediaId)) {
                log.info("video_analysis_discarded_deleted_media mediaId={}", mediaId);
                return;
            }
            execution = materials.claimExecution(mediaId, msg.getUserGoal(), mode, msg.getAdmissionId());
            if (execution == null) {
                // 空领取结果只对当前 admission 的已完成执行成立。若受理已经被替换，
                // 这是旧消息：直接 ACK，不能清理后来任务的 active/attempts 投影。
                if (!materials.isFinishedAdmission(mediaId, msg.getUserGoal(), mode, msg.getAdmissionId())) {
                    log.info("video_analysis_stale_finished_message_ack mediaId={}", mediaId);
                    return;
                }
                finishedAdmission = true;
                AgentState saved = checkpointService.loadResult(mediaId, msg.getUserGoal(), mode);
                if (saved != null && saved.result() != null) {
                    taskEventService.publishAnalysis(mediaId, msg.getUserGoal(), mode,
                            TaskStatus.completed(saved), TaskStage.COMPLETED);
                }
                return;
            }
            FixedMaterialStore.Execution granted = execution;
            long ownerThread = Thread.currentThread().threadId();
            heartbeat = new MaterialLeaseHeartbeat(() -> {
                materials.renewExecution(granted);
                renewLock(lock, ownerThread);
            });
            java.util.concurrent.atomic.AtomicReference<Long> attemptValue = new java.util.concurrent.atomic.AtomicReference<>();
            lifecycle.writeRuntimeProjection(mediaId, () -> {
                attemptValue.set(redisTemplate.opsForValue().increment(attemptsKey));
                redisTemplate.expire(attemptsKey, ACTIVE_TTL);
            });
            if (!mediaService.exists(mediaId)) return;
            Long currentAttempt = attemptValue.get();
            attempt = currentAttempt == null ? 1 : currentAttempt;
            taskEventService.publishAnalysis(mediaId, msg.getUserGoal(), mode,
                    TaskStatus.of(TaskStatus.State.PROCESSING, "视频分析任务开始执行"),
                    TaskStage.CONSUMING);
            if (msg.isRevision()) {
                if (!checkpointService.beginStagedRevision(mediaId, msg.getUserGoal(), mode)) {
                    // The revision marker is removed after success. A broker redelivery after
                    // that point must acknowledge the saved result instead of retrying forever.
                    AgentState completed = checkpointService.loadResult(mediaId, msg.getUserGoal(), mode);
                    if (completed != null && completed.result() != null) {
                        taskEventService.publishAnalysis(mediaId, msg.getUserGoal(), mode,
                                TaskStatus.completed(completed), TaskStage.COMPLETED);
                        return;
                    }
                    throw new IllegalStateException("修订任务状态不存在，等待消息队列重试");
                }
                redisTemplate.delete(completedKey);
            }
            saveStage(mediaId, msg.getUserGoal(), mode, TaskStage.CONSUMING);
            heartbeat.check();
            aiService.asyncAnalyze(mediaId, msg.getUserGoal(), mode, execution);
            heartbeat.check();
            if (msg.isRevision()) {
                checkpointService.completeStagedRevision(mediaId, msg.getUserGoal(), mode);
            }
            if (!mediaService.exists(mediaId)) {
                mediaService.purgeRuntimeArtifacts(mediaId);
                log.info("video_analysis_cleanup_after_media_deleted mediaId={}", mediaId);
                return;
            }
            lifecycle.writeRuntimeProjection(mediaId, () -> redisTemplate.opsForValue().set(
                    completedKey, String.valueOf(mediaId), Duration.ofDays(7)));
            AgentState completed = checkpointService.loadResult(mediaId, msg.getUserGoal(), mode);
            if (completed != null && completed.result() != null) {
                taskEventService.publishAnalysis(mediaId, msg.getUserGoal(), mode,
                        TaskStatus.completed(completed), TaskStage.COMPLETED);
            }
        } catch (FixedMaterialStore.AuthorizationRejectedException e) {
            // 受理缺失、过期或已被替换时，重投不会改变结果。不要清理当前 scope 的
            // active/attempts，它们可能属于较新的 admission；仅记录诊断并 ACK。
            log.info("video_analysis_stale_admission_ack mediaId={} reason={}", mediaId, e.getMessage());
            return;
        } catch (FixedMaterialStore.MaterialCoordinationException e) {
            retrying = true;
            if (attempt > 0) redisTemplate.opsForValue().decrement(attemptsKey);
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (!mediaService.exists(mediaId)) return;
            retrying = true;
            throw new IllegalStateException("等待共享分析结果时被中断，交由消息队列重试", e);
        } catch (AgentLoopService.BudgetExceededException e) {
            if (!mediaService.exists(mediaId)) return;
            saveStage(mediaId, msg.getUserGoal(), mode, TaskStage.BUDGET_EXHAUSTED);
            taskEventService.publishAnalysis(mediaId, msg.getUserGoal(), mode,
                    TaskStatus.of(TaskStatus.State.FAILED, e.getMessage()),
                    TaskStage.BUDGET_EXHAUSTED);
            log.warn("video_analysis_budget_exhausted mediaId={} reason={}", mediaId, e.getMessage());
            return;
        } catch (Exception e) {
            if (!mediaService.exists(mediaId)) {
                log.info("video_analysis_discarded_after_deletion mediaId={}", mediaId);
                return;
            }
            // 参数非法、资源不存在、越权这类失败重投多少次都一样，直接收敛到失败台账，
            // 不再浪费两轮完整的 ASR + LLM 流水线。
            boolean permanent = isPermanentFailure(e);
            if (!permanent && acquired && attempt > 0 && attempt < MAX_DELIVERY_ATTEMPTS) {
                // 重试期间 active 不能掉，不然前端会以为任务结束，又塞进来一份相同工作。
                retrying = true;
                lifecycle.writeRuntimeProjection(mediaId, () -> redisTemplate.expire(activeKey, ACTIVE_TTL));
                saveStage(mediaId, msg.getUserGoal(), mode, TaskStage.RETRYING);
                taskEventService.publishAnalysis(mediaId, msg.getUserGoal(), mode,
                        TaskStatus.of(TaskStatus.State.PROCESSING, "本次执行失败，等待消息队列重试"),
                        TaskStage.RETRYING);
                log.warn("video_analysis_retry_scheduled mediaId={} attempt={}", mediaId, attempt, e);
                throw new IllegalStateException("视频分析消费失败，交由 RocketMQ 重试", e);
            }
            if (acquired && (permanent || attempt >= MAX_DELIVERY_ATTEMPTS)) {
                try {
                    // 到这里就别无限重放了，原消息留到失败主题，后面排查还有抓手。
                    try {
                        failedTaskService.record(msg, attempt, e);
                    } catch (RuntimeException recordError) {
                        e.addSuppressed(recordError);
                        log.error("failed_analysis_record_write_failed mediaId={}", mediaId, recordError);
                    }
                    rocketMQTemplate.convertAndSend(deadLetterTopic, msg);
                    saveStage(mediaId, msg.getUserGoal(), mode, TaskStage.DEAD_LETTERED);
                    taskEventService.publishAnalysis(mediaId, msg.getUserGoal(), mode,
                            TaskStatus.of(TaskStatus.State.FAILED, "分析失败，已进入人工处理队列"),
                            TaskStage.DEAD_LETTERED);
                    log.error("video_analysis_dead_lettered mediaId={} attempts={} permanent={}",
                            mediaId, attempt, permanent, e);
                    return;
                } catch (RuntimeException deadLetterError) {
                    retrying = true;
                    deadLetterError.addSuppressed(e);
                    log.error("video_analysis_dead_letter_dispatch_failed mediaId={}", mediaId, deadLetterError);
                    throw deadLetterError;
                }
            }
            log.error("video_analysis_consume_failed mediaId={}", mediaId, e);
            throw new IllegalStateException("视频分析消费失败", e);
        } finally {
            if (heartbeat != null) heartbeat.close();
            if (execution != null) {
                try {
                    if (retrying) materials.releaseExecution(execution);
                    else materials.finishExecution(execution);
                } catch (RuntimeException endError) {
                    log.warn("analysis_execution_settlement_failed mediaId={}", mediaId, endError);
                }
            }
            if (acquired) {
                try {
                    if (!retrying && (execution != null || finishedAdmission)) {
                        redisTemplate.delete(java.util.List.of(activeKey, attemptsKey));
                    }
                } catch (RuntimeException cleanupError) {
                    // 投影清理失败也要释放当前持有的锁，让后续消费者及时接管。
                    log.warn("video_analysis_active_cleanup_failed mediaId={}", mediaId, cleanupError);
                } finally {
                    if (lock.isHeldByCurrentThread()) lock.unlock();
                }
            }
        }
    }

    /** 结构性校验：返回拒绝原因，合法则返回 null。 */
    private void renewLock(RLock lock, long ownerThread) {
        try {
            if (!lock.isHeldByThread(ownerThread)
                    || !Boolean.TRUE.equals(lock.tryLockAsync(0, 120, TimeUnit.SECONDS, ownerThread)
                    .toCompletableFuture().get(10, TimeUnit.SECONDS))) {
                throw new FixedMaterialStore.MaterialCoordinationException("目标协调锁已失效");
            }
            // 同一持有者重入会更新显式租约，随后归还本次重入计数。
            lock.unlockAsync(ownerThread).toCompletableFuture().get(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new FixedMaterialStore.MaterialCoordinationException("协调锁续租被中断", interrupted);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failed) {
            throw new FixedMaterialStore.MaterialCoordinationException("协调锁续租失败", failed);
        }
    }

    private String rejectionReason(AnalysisTaskMsg msg) {
        if (msg == null) return "消息体为空";
        if (msg.getMediaId() == null) return "缺少 mediaId";
        if (msg.getUserGoal() == null || msg.getUserGoal().isBlank()) return "缺少分析目标";
        if (!msg.hasSupportedAction()) return "不支持的 action=" + msg.getAction();
        if (msg.getAdmissionId() == null || msg.getAdmissionId().isBlank()) return "缺少持久受理身份";
        return null;
    }

    /**
     * 毒消息收敛。结构性非法的消息重投多少次都不会变好，因此落台账 + 转投失败主题后正常返回
     * （相当于 ACK）。这一步是必需的：原先校验失败直接抛出，既不进 catch 也不进 finally，
     * 会被 Broker 按默认次数反复重投，且台账、任务事件、日志三处都看不到它。
     *
     * <p>确认的前提是「至少留下了一条可追溯记录」：台账与失败主题只要有一个写成功就可以确认，
     * 两个都失败则必须拒绝确认，否则消息会被静默丢弃且无处可查。
     */
    private void discardPoisonMessage(AnalysisTaskMsg msg, String reason) {
        log.error("video_analysis_poison_message reason={} payload={}", reason, describe(msg));
        if (msg == null) return;

        IllegalArgumentException error =
                new IllegalArgumentException("invalid video analysis message: " + reason);
        boolean recorded = false;
        boolean deadLettered = false;
        try {
            failedTaskService.record(msg, 0, error);
            recorded = true;
        } catch (RuntimeException recordError) {
            log.error("poison_message_record_failed payload={}", describe(msg), recordError);
        }
        try {
            rocketMQTemplate.convertAndSend(deadLetterTopic, msg);
            deadLettered = true;
        } catch (RuntimeException dispatchError) {
            log.error("poison_message_dead_letter_failed payload={}", describe(msg), dispatchError);
        }

        if (!recorded && !deadLettered) {
            // 台账与失败主题双双不可用（例如 DB 与 Broker 同时故障）时，确认消息等于把它彻底丢掉：
            // 既没有台账可查、也没有失败主题可捞。此处必须拒绝确认，让 RocketMQ 重投，
            // 等依赖恢复后再收敛。同时不清理幂等键，任务对用户仍保持“处理中”而不是凭空消失。
            throw new IllegalStateException(
                    "毒消息无法收敛：失败台账与失败主题均不可用，拒绝确认以避免消息丢失", error);
        }
        // 非法或旧消息没有当前授权，不能清除后来受理的目标状态。
    }

    /** 只记录消息摘要，不打印完整目标文本，避免日志里混入长文本或用户敏感内容。 */
    private String describe(AnalysisTaskMsg msg) {
        if (msg == null) return "null";
        return "mediaId=" + msg.getMediaId()
                + " action=" + msg.getAction()
                + " contentHash=" + msg.getContentHash()
                + " goalLength=" + (msg.getUserGoal() == null ? 0 : msg.getUserGoal().length());
    }

    /**
     * 判断是否为「重投也不会成功」的失败。必须沿 cause 链向下找：
     * AiService / VideoContextService / SegmentedTranscriptionService 会把根因层层包进
     * IllegalStateException，只看最外层异常类型什么都判断不出来。
     */
    private boolean isPermanentFailure(Throwable error) {
        Throwable current = error;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
            // 含 NumberFormatException：解析脏数据是确定性失败，重投拿到的还是同一份数据，
            // 不会自愈，因此同样按永久失败收敛。
            if (current instanceof IllegalArgumentException
                    || current instanceof SecurityException
                    || current instanceof NoSuchElementException) {
                return true;
            }
            if (current.getCause() == current) break;
            current = current.getCause();
        }
        return false;
    }

    private void saveStage(Long mediaId, String goal, AnalysisMode mode, TaskStage stage) {
        try {
            checkpointService.saveStage(mediaId, goal, mode, stage);
        } catch (RuntimeException e) {
            log.warn("analysis_stage_checkpoint_failed mediaId={} stage={}", mediaId, stage, e);
        }
    }
}
