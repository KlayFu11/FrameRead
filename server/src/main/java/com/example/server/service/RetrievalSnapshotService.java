package com.example.server.service;

import com.example.server.dto.FixedMediaMaterials;
import com.example.server.dto.MediaCleanupResource;
import com.example.server.dto.RetrievalBinding;
import com.example.server.dto.RetrievalSnapshot;
import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.AgentCheckpointMapper;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.utils.EmbeddingUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** 同源检索派生的持久所有者；查询不领取、不构建、不更新索引。 */
@Service
public class RetrievalSnapshotService {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(RetrievalSnapshotService.class);
    static final String PUBLISHED = "media:retrieval:published";
    static final String BUILD = "media:retrieval:build";
    private static final long LEASE_MS = 120_000;
    private static final int MAX_PAYLOAD_BYTES = 16 * 1024 * 1024;
    private final MediaFileMapper media;
    private final AgentCheckpointMapper checkpoints;
    private final MediaLifecycleService lifecycle;
    private final FixedMaterialStore materials;
    private final VideoChunkingService chunking;
    private final QdrantVectorStore vectors;
    private final EmbeddingUtils embeddings;
    private final ObjectMapper json;
    private final TransactionTemplate transactions;
    private final AnalysisCallLedger callLedger;
    @Value("${frameread.retrieval.preparation-ms:600000}") private long preparationMs = 600_000;
    @Value("${frameread.retrieval.version:s5-v1}") private String rulesVersion = "s5-v1";
    @Value("${ai.deepseek.model:unknown}") private String summaryModel = "unknown";
    @Value("${frameread.retrieval.max-calls:128}") private long maxCalls = 128;
    @Value("${agent.budget.max-estimated-tokens:50000}") private long maxTokens = 50_000;
    @Value("${agent.budget.max-estimated-cost:0}") private double maxCost;

    public RetrievalSnapshotService(MediaFileMapper media, AgentCheckpointMapper checkpoints,
                                    MediaLifecycleService lifecycle, FixedMaterialStore materials,
                                    VideoChunkingService chunking, QdrantVectorStore vectors,
                                    EmbeddingUtils embeddings, ObjectMapper json,
                                    PlatformTransactionManager transactions) {
        this(media, checkpoints, lifecycle, materials, chunking, vectors, embeddings, json,
                transactions, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public RetrievalSnapshotService(MediaFileMapper media, AgentCheckpointMapper checkpoints,
                                    MediaLifecycleService lifecycle, FixedMaterialStore materials,
                                    VideoChunkingService chunking, QdrantVectorStore vectors,
                                    EmbeddingUtils embeddings, ObjectMapper json,
                                    PlatformTransactionManager transactions,
                                    AnalysisCallLedger callLedger) {
        this.media = media; this.checkpoints = checkpoints; this.lifecycle = lifecycle; this.materials = materials;
        this.chunking = chunking; this.vectors = vectors; this.embeddings = embeddings; this.json = json;
        this.callLedger = callLedger;
        this.transactions = new TransactionTemplate(transactions);
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public RetrievalSnapshot load(Long mediaId, VideoContext context) {
        String fingerprint = fingerprint(context);
        MediaFile row = lifecycle.requireActive(mediaId);
        if (!inputMatches(row, context, fingerprint)) return null;
        Published current = published(mediaId);
        if (current == null || !fingerprint.equals(current.snapshot.binding().fingerprint())
                || !version().equals(current.snapshot.binding().version())
                || !mediaId.equals(current.snapshot.binding().mediaId())
                || !sameRawMaterials(context, current.snapshot.chunks())) return null;
        lifecycle.requireActive(mediaId);
        return current.snapshot;
    }

    public RetrievalSnapshot prepare(Long mediaId, VideoContext context, FixedMaterialStore.Execution execution) {
        if (execution == null || !mediaId.equals(execution.mediaId()))
            throw new SecurityException("派生构建缺少有效分析执行授权");
        try (var phase = AgentExecutionBudget.open(preparationWindow(execution))) {
            return build(mediaId, context, execution, false);
        } catch (AgentExecutionBudget.DeadlineExceededException budget) {
            throw new AgentLoopService.BudgetExceededException(budget.getMessage(), budget);
        }
    }

    /** 同受理重投共用持久用量，阶段窗口只缩短时间，不重置历史消耗。 */
    public AgentExecutionBudget.Scope executionBudget(FixedMaterialStore.Execution execution) {
        if (execution == null) throw new SecurityException("缺少执行授权");
        long remaining = execution.deadlineMs() - now();
        if (remaining <= 0) throw new AgentExecutionBudget.DeadlineExceededException("受理期限已耗尽");
        return openBudget(remaining, execution.mediaId(), execution.admissionId(), execution, null);
    }

    public RetrievalSnapshot repair(Long mediaId) {
        lifecycle.requireActive(mediaId);
        FixedMediaMaterials fixed = materials.read(mediaId);
        VideoContext context;
        if (fixed != null) {
            var text = fixed.text();
            context = fixed.context().bind(new VideoContext.MaterialBinding(fixed.fingerprint(), "media:fixed-materials",
                    text == null ? "NONE" : text.kind(), text == null ? "UNKNOWN" : text.precision()));
        } else {
            context = read(mediaId, "media:context", VideoContext.class);
            if (context == null) throw new VideoContextNotReadyException();
        }
        try (var phase = AgentExecutionBudget.open(preparationMs)) {
            return build(mediaId, context, null, true);
        } catch (AgentExecutionBudget.DeadlineExceededException budget) {
            throw new AgentLoopService.BudgetExceededException(budget.getMessage(), budget);
        }
    }

    private RetrievalSnapshot build(Long id, VideoContext context, FixedMaterialStore.Execution execution, boolean maintenance) {
        RetrievalSnapshot existing = load(id, context);
        if (existing != null && !vectors.enabled())
            return new RetrievalSnapshot(existing.binding(), existing.chunks(), false, "VECTOR_DISABLED");
        if (existing != null && existing.vectorReady()) {
            try {
                // 发布事实不证明派生设施从未丢数据；受控修复必须核对完整点集。
                if (vectors.containsAll(existing.binding(), indexableChunks(existing.chunks()))) return existing;
            } catch (RuntimeException unavailable) {
                rethrowTerminal(unavailable);
                // 设施不可用不等于点集丢失；保留已发布事实，只让本次结果降级。
                return new RetrievalSnapshot(existing.binding(), existing.chunks(), false, "VECTOR_UNAVAILABLE");
            }
        }
        Work work = claim(id, context, execution, maintenance, existing);
        try (MaterialLeaseHeartbeat heartbeat = new MaterialLeaseHeartbeat(() -> renew(id, work));
             AgentExecutionBudget.Scope ignored = maintenance
                     ? openBudget(Math.max(1, work.deadline - now()), id, work.operation, null, work)
                     : AgentExecutionBudget.open(Math.max(1, work.deadline - now()))) {
            List<VideoChunk> chunks = new ArrayList<>(work.chunks);
            if (chunks.isEmpty()) chunks.addAll(chunking.partition(context.segments()));
            if (chunks.isEmpty()) throw new IllegalArgumentException("固定材料没有可检索证据");
            for (int i = 0; i < chunks.size(); i++) {
                check(id, work, heartbeat);
                if (chunks.get(i).segmentSummary().isBlank()) {
                    chunks.set(i, chunking.summarize(chunks.get(i)));
                    progress(id, work, chunks);
                }
                check(id, work, heartbeat);
                if (chunks.get(i).embedding().isEmpty()) {
                    chunks.set(i, chunking.vectorize(chunks.get(i)));
                    progress(id, work, chunks);
                }
            }
            check(id, work, heartbeat);
            RetrievalSnapshot local = new RetrievalSnapshot(new RetrievalBinding(id, work.fingerprint,
                    work.version, work.attempt), chunks, false, "LOCAL_READY");
            publishLocal(id, context, work, local);
            if (!vectors.enabled()) return updateVector(id, context, work, local, false, "VECTOR_DISABLED", null);
            List<VideoChunk> indexable = indexableChunks(chunks);
            if (indexable.isEmpty() || hasUnvectorizedText(chunks))
                return updateVector(id, context, work, local, false, "EMBEDDING_UNAVAILABLE", null);
            String reference = encode(local.binding());
            String token = lifecycle.reserveCandidate(id, work.attempt,
                    new MediaCleanupResource("VECTOR_GENERATION", reference), Duration.ofMillis(LEASE_MS));
            boolean known = false;
            boolean writeStarted = false;
            try {
                check(id, work, heartbeat);
                writeStarted = true;
                vectors.upsert(local.binding(), indexable);
                known = true;
                lifecycle.settleCandidate(id, token, true);
                check(id, work, heartbeat);
                return updateVector(id, context, work, local, true, "VECTOR_READY", reference);
            } catch (RuntimeException error) {
                // 写前失败是已知未写，可放弃清理；调用开始后回执未知则保留结算义务。
                if (!known) {
                    try {
                        lifecycle.settleCandidate(id, token, !writeStarted);
                    } catch (RuntimeException settleFailure) {
                        error.addSuppressed(settleFailure);
                    }
                }
                rethrowTerminal(error);
                return updateVector(id, context, work, local, false, "VECTOR_WRITE_UNCONFIRMED", null);
            }
        } catch (AgentExecutionBudget.DeadlineExceededException deadline) {
            throw new AgentLoopService.BudgetExceededException(deadline.getMessage(), deadline);
        } finally {
            release(id, work);
        }
    }

    private Work claim(Long id, VideoContext context, FixedMaterialStore.Execution execution,
                       boolean maintenance, RetrievalSnapshot existing) {
        return transactions.execute(status -> {
            MediaFile row = lifecycle.lockActive(id);
            String fingerprint = fingerprint(context);
            if (!inputMatches(row, context, fingerprint)) throw coordination("RETRIEVAL_INPUT_CHANGED");
            if (!maintenance) materials.requireExecutionLocked(execution);
            Work previous = read(id, BUILD, Work.class);
            if (previous != null && previous.leaseUntil > now()) throw coordination("RETRIEVAL_BUILD_BUSY");
            if (previous != null) lifecycle.abandonCandidates(row, previous.attempt);
            String operation = maintenance ? UUID.randomUUID().toString() : execution.admissionId();
            long remaining = Math.min(preparationWindow(execution), AgentExecutionBudget.remainingMillis());
            long deadline = Math.min(now() + remaining, maintenance ? Long.MAX_VALUE : execution.deadlineMs());
            List<VideoChunk> resumed = existing == null ? List.of() : existing.chunks();
            if (previous != null && fingerprint.equals(previous.fingerprint) && version().equals(previous.version)) {
                if (!previous.chunks.isEmpty() && sameRawMaterials(context, previous.chunks())) resumed = previous.chunks;
                if (operation.equals(previous.operation)) deadline = Math.min(deadline, previous.deadline);
            }
            if (deadline <= now()) throw new AgentExecutionBudget.DeadlineExceededException("派生准备预算已耗尽");
            Work granted = new Work(UUID.randomUUID().toString(), fingerprint, version(), operation, deadline,
                    Math.min(deadline, now() + LEASE_MS), execution, maintenance, resumed);
            save(id, BUILD, granted);
            return granted;
        });
    }

    private void check(Long id, Work work, MaterialLeaseHeartbeat heartbeat) {
        heartbeat.check(); AgentExecutionBudget.check("检索派生"); renew(id, work);
    }

    private void renew(Long id, Work granted) {
        transactions.executeWithoutResult(status -> {
            MediaFile row = lifecycle.lockActive(id);
            Work current = requireWork(id, row, granted);
            long until = Math.min(current.deadline, now() + LEASE_MS);
            save(id, BUILD, current.withLease(until));
            lifecycle.renewCandidates(row, granted.attempt, until);
        });
    }

    private void progress(Long id, Work granted, List<VideoChunk> chunks) {
        transactions.executeWithoutResult(status -> {
            MediaFile row = lifecycle.lockActive(id);
            Work current = requireWork(id, row, granted);
            save(id, BUILD, current.withChunks(chunks));
        });
    }

    private void publishLocal(Long id, VideoContext context, Work work, RetrievalSnapshot snapshot) {
        if (!sameRawMaterials(context, snapshot.chunks())) throw coordination("RETRIEVAL_RAW_MATERIALS_MISMATCH");
        try {
            transactions.executeWithoutResult(status -> {
                MediaFile row = lifecycle.lockActive(id);
                requireWork(id, row, work);
                if (!inputMatches(row, context, work.fingerprint)) throw coordination("RETRIEVAL_INPUT_CHANGED");
                Published old = published(id);
                save(id, PUBLISHED, new Published(snapshot, digest(snapshot)));
                if (old != null && !old.snapshot.binding().generation().equals(work.attempt))
                    lifecycle.retireVectorGeneration(row, encode(old.snapshot.binding()));
            });
        } catch (RuntimeException commitUnknown) {
            rethrowTerminal(commitUnknown);
            confirmCommit(id, snapshot, false, commitUnknown);
        }
    }

    private RetrievalSnapshot updateVector(Long id, VideoContext context, Work work, RetrievalSnapshot local,
                                            boolean ready, String state, String adoptedReference) {
        RetrievalSnapshot next = new RetrievalSnapshot(local.binding(), local.chunks(), ready, state);
        try {
            transactions.executeWithoutResult(status -> {
                MediaFile row = lifecycle.lockActive(id);
                requireWork(id, row, work);
                if (!inputMatches(row, context, work.fingerprint)) throw coordination("RETRIEVAL_INPUT_CHANGED");
                Published current = published(id);
                if (current == null || !current.snapshot.binding().equals(local.binding())) throw coordination("RETRIEVAL_PUBLICATION_LOST");
                if (adoptedReference != null) lifecycle.adoptCandidates(row, work.attempt, java.util.Set.of(adoptedReference));
                save(id, PUBLISHED, new Published(next, digest(next)));
            });
            return next;
        } catch (RuntimeException commitUnknown) {
            rethrowTerminal(commitUnknown);
            return confirmCommit(id, next, ready, commitUnknown);
        }
    }

    private RetrievalSnapshot confirmCommit(Long id, RetrievalSnapshot expected, boolean vectorReady, RuntimeException error) {
        try {
            Published actual = transactions.execute(status -> { lifecycle.lockActive(id); return published(id); });
            if (actual != null && actual.snapshot.binding().equals(expected.binding())
                    && (!vectorReady || actual.snapshot.vectorReady())) return actual.snapshot;
        } catch (RuntimeException unknown) {
            error.addSuppressed(unknown);
            throw new FixedMaterialStore.MaterialCoordinationException("RETRIEVAL_COMMIT_UNKNOWN", error);
        }
        throw new FixedMaterialStore.MaterialCoordinationException("RETRIEVAL_COMMIT_NOT_CONFIRMED", error);
    }

    private void release(Long id, Work granted) {
        try {
            transactions.executeWithoutResult(status -> {
                MediaFile row = media.lockById(id);
                if (row == null || Boolean.TRUE.equals(row.getDeleted())) return;
                Work current = read(id, BUILD, Work.class);
                if (current != null && current.attempt.equals(granted.attempt)) {
                    save(id, BUILD, current.withLease(0));
                    lifecycle.abandonCandidates(row, current.attempt);
                }
            });
        } catch (RuntimeException cleanupFailure) {
            // 提交未知时保留租约和资源依据，不能猜测采用结果或删除对象。
            log.warn("retrieval_release_unconfirmed mediaId={} type={}", id, cleanupFailure.getClass().getSimpleName());
        }
    }

    private Work requireWork(Long id, MediaFile row, Work granted) {
        Work current = read(id, BUILD, Work.class);
        if (current == null || !current.attempt.equals(granted.attempt) || current.leaseUntil <= now()
                || current.deadline <= now()) throw coordination("RETRIEVAL_BUILD_LOST");
        if (!current.maintenance) materials.requireExecutionLocked(current.execution);
        if (!Objects.equals(row.getFixedMaterialsFingerprint(), current.fingerprint.startsWith("legacy:") ? null : current.fingerprint))
            throw coordination("RETRIEVAL_INPUT_CHANGED");
        if (current.fingerprint.startsWith("legacy:")) {
            VideoContext legacy = read(id, "media:context", VideoContext.class);
            if (legacy == null || !current.fingerprint.equals(fingerprint(legacy))) throw coordination("RETRIEVAL_INPUT_CHANGED");
        }
        return current;
    }

    private long preparationWindow(FixedMaterialStore.Execution execution) {
        return execution == null || execution.policy() == null ? preparationMs : execution.policy().preparationMs();
    }

    private AgentExecutionBudget.Scope openBudget(long remaining, Long id, String operation,
                                                   FixedMaterialStore.Execution execution, Work work) {
        AnalysisBudgetPolicy policy = execution == null ? null : execution.policy();
        long callLimit = policy == null ? maxCalls : policy.maxCalls();
        long tokenLimit = policy == null ? maxTokens : policy.maxTokens();
        double costLimit = policy == null ? maxCost : policy.maxCost();
        return AgentExecutionBudget.open(remaining, callLimit, tokenLimit, costLimit,
                accounting(id, operation, execution, work, callLimit, tokenLimit, costLimit));
    }

    private AgentExecutionBudget.BudgetListener accounting(Long id, String operation,
                                                           FixedMaterialStore.Execution execution, Work work,
                                                           long callLimit, long tokenLimit, double costLimit) {
        String key = "media:retrieval:usage:" + digest(operation);
        String admissionId = execution == null ? null : execution.admissionId();
        return new AgentExecutionBudget.BudgetListener() {
            @Override public String onCallRegistered(String category) {
                String callId = UUID.randomUUID().toString();
                accountingTransaction(() -> {
                    MediaFile row = lifecycle.lockActive(id);
                    if (execution != null) materials.requireExecutionLocked(execution);
                    if (work != null) requireWork(id, row, work);
                    Usage prior = read(id, key, Usage.class);
                    if (prior == null) prior = new Usage(0, 0, 0, 0, 0);
                    int lost = callLedger == null ? 0 : callLedger.markLost(id, operation);
                    if (lost > 0) {
                        prior = new Usage(prior.calls, prior.tokens, prior.cost,
                                prior.unknown + lost, Math.max(0, prior.pending - lost));
                    }
                    if (prior.calls >= callLimit || prior.tokens >= tokenLimit
                            || (costLimit > 0 && (prior.cost >= costLimit || prior.unknown > 0 || prior.pending > 0)))
                        throw new AgentExecutionBudget.BudgetExceededException("已耗尽同受理累计预算");
                    save(id, key, new Usage(prior.calls + 1, prior.tokens, prior.cost, prior.unknown, prior.pending + 1));
                    if (callLedger != null) {
                        callLedger.register(id, admissionId, operation, category, callId);
                    }
                    return null;
                });
                return callId;
            }

            @Override public void onUsage(String category, long tokens, double cost, boolean known) {
                Usage total = accountingTransaction(() -> {
                    lifecycle.lockActive(id);
                    Usage prior = read(id, key, Usage.class);
                    if (prior == null || prior.pending < 1) throw coordination("RETRIEVAL_USAGE_WITHOUT_CALL");
                    Usage next = new Usage(prior.calls, Math.addExact(prior.tokens, tokens), prior.cost + cost,
                            prior.unknown + (known ? 0 : 1), prior.pending - 1);
                    save(id, key, next);
                    return next;
                });
                // 超限用量也先保存，避免异常回滚后被下一次消费当作未发生。
                if (total.tokens > tokenLimit || (costLimit > 0 && (total.cost > costLimit || !known)))
                    throw new AgentExecutionBudget.BudgetExceededException("已超出同受理累计用量或费用预算");
            }

            @Override public void onCallSettled(String callId, String outcome, long tokens,
                                                double cost, String diagnostic) {
                if (callLedger == null || callId == null) return;
                accountingTransaction(() -> {
                    lifecycle.lockActive(id);
                    callLedger.settle(callId, outcome, tokens, cost, diagnostic);
                    return null;
                });
            }
        };
    }

    private <T> T accountingTransaction(java.util.function.Supplier<T> action) {
        try { return transactions.execute(status -> action.get()); }
        catch (RuntimeException error) {
            rethrowTerminal(error);
            throw new FixedMaterialStore.MaterialCoordinationException("RETRIEVAL_ACCOUNTING_UNAVAILABLE", error);
        }
    }

    private Published published(Long id) {
        String payload = checkpoints.findPayload(id, PUBLISHED);
        if (payload == null) return null;
        try {
            if (payload.getBytes(StandardCharsets.UTF_8).length > MAX_PAYLOAD_BYTES) return null;
            Published published = json.readValue(payload, Published.class);
            return published != null && published.snapshot != null && digest(published.snapshot).equals(published.checksum) ? published : null;
        } catch (com.fasterxml.jackson.core.JsonProcessingException corrupt) { return null; }
    }

    private boolean inputMatches(MediaFile row, VideoContext context, String fingerprint) {
        if (context.binding() != null) return fingerprint.equals(row.getFixedMaterialsFingerprint());
        if (row.getFixedMaterialsFingerprint() != null) return false;
        VideoContext legacy = read(row.getId(), "media:context", VideoContext.class);
        return legacy != null && fingerprint.equals(fingerprint(legacy));
    }

    String fingerprint(VideoContext context) {
        if (context == null) throw new IllegalArgumentException("检索缺少固定上下文");
        return context.binding() == null ? "legacy:" + digest(context.withGoal("")) : context.binding().fingerprint();
    }

    private boolean sameRawMaterials(VideoContext context, List<VideoChunk> chunks) {
        // 恢复过程不能只信指纹标签；原始观察必须仍与当前权威材料逐项对应。
        java.util.Map<VideoContext.VideoSegment, Integer> expected = new java.util.HashMap<>();
        context.segments().forEach(segment -> expected.merge(segment, 1, Integer::sum));
        for (VideoChunk chunk : chunks) {
            for (VideoContext.VideoSegment segment : chunk.rawSegments()) {
                Integer count = expected.get(segment);
                if (count == null) return false;
                if (count == 1) expected.remove(segment); else expected.put(segment, count - 1);
            }
        }
        return expected.isEmpty();
    }

    private String version() { return rulesVersion + ":" + digest(List.of(summaryModel, String.valueOf(embeddings.compatibilityKey()))); }

    /** 纯画面块没有可嵌入文本，不进入向量批次，也不阻塞其他文本块。 */
    private List<VideoChunk> indexableChunks(List<VideoChunk> chunks) {
        return chunks.stream().filter(chunk -> !chunk.embedding().isEmpty()).toList();
    }

    private boolean hasUnvectorizedText(List<VideoChunk> chunks) {
        return chunks.stream().anyMatch(chunk -> (!chunk.segmentSummary().isBlank() || !chunk.keywords().isEmpty())
                && chunk.embedding().isEmpty());
    }
    private String digest(Object value) { return FixedMaterialFingerprint.sha256(encode(value).getBytes(StandardCharsets.UTF_8)); }
    private String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (com.fasterxml.jackson.core.JsonProcessingException error) { throw new IllegalStateException("检索状态编码失败", error); }
    }

    private void save(Long id, String key, Object value) {
        String payload = encode(value);
        if (payload.getBytes(StandardCharsets.UTF_8).length > MAX_PAYLOAD_BYTES) throw new IllegalArgumentException("检索快照超过保存上限");
        checkpoints.upsert(id, key, "RETRIEVAL", payload);
    }

    private <T> T read(Long id, String key, Class<T> type) {
        String payload = checkpoints.findPayload(id, key);
        if (payload == null) return null;
        try { return json.readValue(payload, type); }
        catch (com.fasterxml.jackson.core.JsonProcessingException error) { throw new IllegalStateException("检索持久状态损坏", error); }
    }

    static void rethrowTerminal(RuntimeException error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof AgentExecutionBudget.DeadlineExceededException deadline) throw deadline;
            if (current instanceof AgentLoopService.BudgetExceededException budget) throw budget;
            if (current instanceof FixedMaterialStore.MaterialCoordinationException lost) throw lost;
            if (current instanceof SecurityException denied) throw denied;
            if (current instanceof java.util.NoSuchElementException deleted) throw deleted;
            current = current.getCause() == current ? null : current.getCause();
        }
    }

    private static long now() { return System.currentTimeMillis(); }
    private static FixedMaterialStore.MaterialCoordinationException coordination(String reason) { return new FixedMaterialStore.MaterialCoordinationException(reason); }
    private record Published(RetrievalSnapshot snapshot, String checksum) { }
    private record Usage(long calls, long tokens, double cost, long unknown, long pending) { }
    private record Work(String attempt, String fingerprint, String version, String operation, long deadline,
                        long leaseUntil, FixedMaterialStore.Execution execution, boolean maintenance, List<VideoChunk> chunks) {
        Work { chunks = chunks == null ? List.of() : List.copyOf(chunks); }
        Work withLease(long value) { return new Work(attempt, fingerprint, version, operation, deadline, value, execution, maintenance, chunks); }
        Work withChunks(List<VideoChunk> value) { return new Work(attempt, fingerprint, version, operation, deadline, leaseUntil, execution, maintenance, value); }
    }
}
