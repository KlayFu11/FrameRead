package com.example.server.service;

import com.example.server.dto.AnalysisMode;
import com.example.server.dto.FixedMediaMaterials;
import com.example.server.dto.VideoContext;
import com.example.server.dto.MediaCleanupResource;
import com.example.server.entity.MediaFile;
import com.example.server.common.ErrorCode;
import com.example.server.exception.BusinessException;
import com.example.server.mapper.AgentCheckpointMapper;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.utils.MinioUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
public class FixedMaterialStore {
    private static final Logger log = LoggerFactory.getLogger(FixedMaterialStore.class);
    private static final long LEASE_MS = 120_000;
    private static final long MAX_FRAME_BYTES = 32L * 1024 * 1024;
    private static final String BUILD = "media:material-build";
    private static final String MANIFEST = "media:fixed-materials";
    private final MediaFileMapper media;
    private final AgentCheckpointMapper checkpoints;
    private final MediaLifecycleService lifecycle;
    private final MinioUtils objects;
    private final ObjectMapper json;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final AnalysisWorkService work;
    private ReuseCandidateService reuse;

    /** 复用提示是可选投影；测试装配可以直接省略。 */
    @Autowired(required = false)
    void setReuseCandidateService(ReuseCandidateService reuse) {
        this.reuse = reuse;
    }

    public FixedMaterialStore(MediaFileMapper media, AgentCheckpointMapper checkpoints,
                              MediaLifecycleService lifecycle, MinioUtils objects, ObjectMapper json,
                              PlatformTransactionManager manager) {
        this(media, checkpoints, lifecycle, objects, json, manager, Clock.systemUTC());
    }

    FixedMaterialStore(MediaFileMapper media, AgentCheckpointMapper checkpoints,
                       MediaLifecycleService lifecycle, MinioUtils objects, ObjectMapper json,
                       PlatformTransactionManager manager, Clock clock) {
        this(media, checkpoints, lifecycle, objects, json, manager,
                new AnalysisWorkService(media, checkpoints, json, manager, clock), clock);
    }

    @Autowired
    public FixedMaterialStore(MediaFileMapper media, AgentCheckpointMapper checkpoints, MediaLifecycleService lifecycle,
                              MinioUtils objects, ObjectMapper json, PlatformTransactionManager manager,
                              AnalysisWorkService work) {
        this(media, checkpoints, lifecycle, objects, json, manager, work, Clock.systemUTC());
    }

    private FixedMaterialStore(MediaFileMapper media, AgentCheckpointMapper checkpoints,
                               MediaLifecycleService lifecycle, MinioUtils objects, ObjectMapper json,
                               PlatformTransactionManager manager, AnalysisWorkService work, Clock clock) {
        this.media = media; this.checkpoints = checkpoints; this.lifecycle = lifecycle;
        this.objects = objects; this.json = json; this.clock = clock;
        this.work = work;
        this.transactions = new TransactionTemplate(manager);
        this.transactions.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    String admit(Long mediaId, String goal, AnalysisMode mode) {
        var message = new AnalysisTaskMsg(mediaId, AnalysisTaskMsg.START_ANALYSIS, null, goal, mode.name());
        work.admit(message, () -> false, () -> {});
        return message.getAdmissionId() == null ? work.current(mediaId, goal, mode).admissionId : message.getAdmissionId();
    }

    Execution claimExecution(Long mediaId, String goal, AnalysisMode mode, String admissionId) {
        var message = new AnalysisTaskMsg(mediaId, AnalysisTaskMsg.START_ANALYSIS, null, goal, mode.name());
        message.setAdmissionId(admissionId);
        message.setProtocolVersion(AnalysisWorkService.PROTOCOL);
        return work.claim(message, () -> {});
    }

    /**
     * 确认一个空领取结果是否确实对应当前 admission 的已完成执行。
     *
     * <p>消费者只有在这个确认成功时才可以清理 active/attempts 投影；旧 admission
     * 或受理状态已被替换的消息必须原样 ACK，不能触碰后来任务的运行状态。</p>
     */
    boolean isFinishedAdmission(Long mediaId, String goal, AnalysisMode mode, String admissionId) {
        var current = work.current(mediaId, goal, mode);
        return current != null && Objects.equals(admissionId, current.admissionId)
                && current.stage == com.example.server.dto.TaskStage.COMPLETED;
    }

    void renewExecution(Execution execution) {
        work.renew(execution);
    }

    void finishExecution(Execution execution) {
        work.finish(execution, () -> {});
    }

    void releaseExecution(Execution execution) {
        work.release(execution);
    }

    public BuildClaim claimBuild(Execution execution) {
        return transactions.execute(status -> {
            MediaFile row = requireActive(execution.mediaId);
            authorized(execution);
            if (row.getFixedMaterialsFingerprint() != null) throw unavailable("MATERIALS_ALREADY_FIXED");
            BuildState existing = load(execution.mediaId, BUILD, BuildState.class);
            long now = clock.millis();
            if (existing != null && existing.leaseUntil > now) throw unavailable("MATERIAL_BUILD_BUSY");
            if (existing != null) lifecycle.abandonCandidates(row, existing.attemptId);
            String attempt = UUID.randomUUID().toString();
            save(execution.mediaId, BUILD, new BuildState(attempt, execution, Math.min(execution.deadlineMs, now + LEASE_MS)));
            return new BuildClaim(execution.mediaId, attempt, execution);
        });
    }

    public void renewBuild(BuildClaim claim) {
        transactions.executeWithoutResult(status -> {
            MediaFile row = requireActive(claim.mediaId);
            requireBuild(claim);
            long deadline = Math.min(claim.execution.deadlineMs, clock.millis() + LEASE_MS);
            save(claim.mediaId, BUILD, new BuildState(claim.attemptId, claim.execution, deadline));
            lifecycle.renewCandidates(row, claim.attemptId, deadline);
        });
    }

    public FixedMediaMaterials read(Long mediaId) {
        return readInternal(mediaId, true);
    }

    /** 读取已发布固定材料但跳过无关关键帧全量下载哈希，用于单帧查询等高频只读路径。 */
    public FixedMediaMaterials readWithoutFrameAudit(Long mediaId) {
        return readInternal(mediaId, false);
    }

    private FixedMediaMaterials readInternal(Long mediaId, boolean verifyAllFrames) {
        // 真源读取不得落入调用方旧事务的快照，也不消费 Redis 授权缓存；只读查询无需排他行锁。
        Manifest manifest = transactions.execute(status -> {
            MediaFile row = requireActiveRead(mediaId);
            if (row.getFixedMaterialsFingerprint() == null) {
                if (checkpoints.findPayload(mediaId, MANIFEST) != null) throw materialsUnavailable();
                return null;
            }
            Manifest fixed;
            try { fixed = load(mediaId, MANIFEST, Manifest.class); }
            catch (RuntimeException error) { throw materialsUnavailable("MATERIAL_MANIFEST_READ_FAILED", error); }
            if (fixed == null || !Objects.equals(row.getFixedMaterialsFingerprint(), fixed.fingerprint)
                    || !Objects.equals(row.getFixedMaterialsAttemptId(), fixed.attemptId)
                    || fixed.objectName == null || fixed.payloadSha256 == null) {
                throw materialsUnavailable("MATERIAL_MANIFEST_MISMATCH");
            }
            return fixed;
        });
        if (manifest == null) return null;
        try {
            ByteArrayOutputStream output = new ByteArrayOutputStream() {
                private void capacity(int size) {
                    if ((long) count + size > 96L * 1024 * 1024) throw materialsUnavailable();
                }
                @Override public synchronized void write(byte[] bytes, int off, int len) {
                    capacity(len); super.write(bytes, off, len);
                }
                @Override public synchronized void write(int value) { capacity(1); super.write(value); }
            };
            objects.copyObjectTo(manifest.objectName, output);
            byte[] bytes = output.toByteArray();
            if (!FixedMaterialFingerprint.sha256(bytes).equals(manifest.payloadSha256)) {
                throw materialsUnavailable("MATERIAL_PAYLOAD_DIGEST_MISMATCH");
            }
            FixedMediaMaterials result = json.readValue(bytes, FixedMediaMaterials.class);
            if (!Objects.equals(result.fingerprint(), manifest.fingerprint) || result.context() == null
                    || !Objects.equals(result.fingerprint(), FixedMaterialFingerprint.calculate(result))) {
                throw materialsUnavailable("MATERIAL_PAYLOAD_FINGERPRINT_MISMATCH");
            }
            validateContext(mediaId, result);
            if (verifyAllFrames) {
                verifyAvailableFrames(result);
            }
            lifecycle.requireActive(mediaId);
            return result;
        } catch (BusinessException failure) {
            throw failure;
        } catch (Exception error) {
            throw materialsUnavailable("MATERIAL_SNAPSHOT_READ_FAILED", error);
        }
    }

    /** 验证已保存表示与上下文一致，图片引用只能属于当前媒体。 */
    private void validateContext(Long mediaId, FixedMediaMaterials materials) {
        for (var frame : materials.frames()) {
            if ("AVAILABLE".equals(frame.objectStatus())
                    && !objects.isManagedFile(frame.objectUrl(), "media/" + mediaId + "/evidence-frames")) {
                throw materialsUnavailable("MATERIAL_FRAME_OWNERSHIP_MISMATCH");
            }
        }
        VideoContext expected = FixedMaterialContext.compose(materials.context().source(), materials.text(), materials.frames());
        if (!expected.segments().equals(materials.context().segments()) || expected.segments().isEmpty()) {
            throw materialsUnavailable("MATERIAL_CONTEXT_MISMATCH");
        }
    }

    /** 固定 context 依赖的帧必须仍是同一受管对象，不能只验证材料 JSON 本身。 */
    private void verifyAvailableFrames(FixedMediaMaterials materials) {
        for (FixedMediaMaterials.FrameMaterial frame : materials.frames()) {
            if (!"AVAILABLE".equals(frame.objectStatus())) continue;
            if (frame.objectUrl() == null || frame.objectUrl().isBlank()
                    || !objects.isEvidenceFrame(frame.objectUrl())
                    || frame.sha256() == null || !frame.sha256().matches("[0-9a-fA-F]{64}")) {
                throw materialsUnavailable("MATERIAL_FRAME_METADATA_INVALID");
            }
            try {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                HashingOutputStream sink = new HashingOutputStream(digest, MAX_FRAME_BYTES);
                objects.copyManagedFileTo(frame.objectUrl(), sink);
                if (sink.count == 0 || !frame.sha256().equalsIgnoreCase(HexFormat.of().formatHex(digest.digest()))) {
                    throw materialsUnavailable("MATERIAL_FRAME_DIGEST_MISMATCH");
                }
            } catch (java.security.NoSuchAlgorithmException impossible) {
                throw new IllegalStateException(impossible);
            } catch (BusinessException failure) {
                throw failure;
            } catch (RuntimeException unavailable) {
                throw materialsUnavailable("MATERIAL_FRAME_READ_FAILED", unavailable);
            }
        }
    }

    private static final class HashingOutputStream extends OutputStream {
        private final MessageDigest digest;
        private final long maxBytes;
        private long count;

        private HashingOutputStream(MessageDigest digest, long maxBytes) {
            this.digest = digest;
            this.maxBytes = maxBytes;
        }

        @Override public void write(int value) {
            ensureCapacity(1);
            digest.update((byte) value);
            count++;
        }

        @Override public void write(byte[] bytes, int offset, int length) {
            ensureCapacity(length);
            digest.update(bytes, offset, length);
            count += length;
        }

        private void ensureCapacity(int length) {
            if (length < 0 || count > maxBytes - length) throw new IllegalStateException("帧对象超过读取上限");
        }
    }

    public FixedMediaMaterials publish(BuildClaim claim, FixedMediaMaterials candidate) {
        Objects.requireNonNull(candidate, "candidate");
        if (candidate.context() == null || candidate.fingerprint() == null || !candidate.fingerprint().matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("固定材料必须包含上下文与 SHA-256 指纹");
        if (!candidate.fingerprint().equals(FixedMaterialFingerprint.calculate(candidate)))
            throw new IllegalArgumentException("固定材料指纹不匹配");
        validateContext(claim.mediaId, candidate);
        transactions.executeWithoutResult(status -> { requireActive(claim.mediaId); requireBuild(claim); });
        String key = "media/" + claim.mediaId + "/materials/" + claim.attemptId + "/" + UUID.randomUUID() + ".json";
        byte[] bytes;
        Path local = null;
        String token = null;
        boolean uploaded = false;
        try {
            bytes = json.writeValueAsBytes(candidate);
            if (bytes.length > 96L * 1024 * 1024) throw new IllegalArgumentException("固定材料超过保存上限");
            local = Files.createTempFile("frameread-materials-", ".json");
            Files.write(local, bytes);
            token = lifecycle.reserveCandidate(claim.mediaId, claim.attemptId,
                    new MediaCleanupResource("OBJECT", objects.objectUrl(key)), Duration.ofMillis(LEASE_MS));
            objects.uploadLocalObject(local.toFile(), key);
            uploaded = true;
            lifecycle.settleCandidate(claim.mediaId, token, true);
        } catch (Exception error) {
            if (token != null && !uploaded) {
                try { lifecycle.settleCandidate(claim.mediaId, token, false); }
                catch (RuntimeException unsettled) { error.addSuppressed(unsettled); }
            }
            throw new MaterialCoordinationException("MATERIAL_OBJECT_PREPARATION_FAILED", error);
        } finally {
            if (local != null) {
                try { Files.deleteIfExists(local); }
                catch (java.io.IOException ignored) { local.toFile().deleteOnExit(); }
            }
        }
        Manifest manifest = new Manifest(claim.attemptId, candidate.fingerprint(), key,
                FixedMaterialFingerprint.sha256(bytes));
        java.util.Set<String> references = new java.util.HashSet<>();
        references.add(objects.objectUrl(key));
        candidate.frames().stream().filter(frame -> "AVAILABLE".equals(frame.objectStatus()))
                .forEach(frame -> references.add(frame.objectUrl()));
        try {
            transactions.executeWithoutResult(status -> {
                MediaFile row = requireActive(claim.mediaId);
                requireBuild(claim);
                if (row.getFixedMaterialsFingerprint() != null) throw unavailable("MATERIALS_ALREADY_FIXED");
                lifecycle.adoptCandidates(row, claim.attemptId, references);
                save(claim.mediaId, MANIFEST, manifest);
                String adoption;
                try {
                    var text = candidate.text();
                    adoption = json.writeValueAsString(new Adoption(text == null ? "NONE" : text.kind(),
                            text == null ? null : text.language(), text == null ? null : text.subtitleType(),
                            text == null ? null : text.precision(), adoptionDiagnostic(text)));
                } catch (Exception error) { throw new IllegalStateException("采用信息编码失败", error); }
                if (media.adoptMaterials(claim.mediaId, claim.attemptId, candidate.fingerprint(), adoption) != 1)
                    throw unavailable("MATERIAL_ADOPTION_LOST");
            });
            registerCandidate(claim.mediaId, candidate.inputIdentity());
            return candidate;
        } catch (RuntimeException commitUnknown) {
            // commit 抛异常不等于回滚；独立事务回查成功后才决定已采用事实。
            try {
                FixedMediaMaterials persisted = read(claim.mediaId);
                if (persisted != null) return persisted;
            } catch (RuntimeException cannotVerify) {
                commitUnknown.addSuppressed(cannotVerify);
                throw new MaterialCoordinationException("MATERIAL_COMMIT_UNKNOWN", commitUnknown);
            }
            throw new MaterialCoordinationException("MATERIAL_COMMIT_NOT_CONFIRMED", commitUnknown);
        }
    }

    /**
     * 把源材料中已核验的帧对象复制到目标媒体的独占前缀并核对摘要。
     *
     * <p>只准备目标对象并登记候选；材料快照和采用事实仍由 {@link #publish} 在目标媒体
     * 短事务中提交。源在复制完成前消失时抛出 {@link ReuseSourceUnavailableException}，
     * 调用方放弃候选并改为本地处理；已经复制成功但最终未被引用的对象由候选清单放弃。</p>
     */
    public List<FixedMediaMaterials.FrameMaterial> copyFrames(BuildClaim claim, FixedMediaMaterials source) {
        Objects.requireNonNull(claim, "claim");
        Objects.requireNonNull(source, "source");
        if (!FixedMaterialReuseIdentity.completeFrames(source.frames()))
            throw new MaterialCoordinationException("REUSE_MATERIAL_MISMATCH");
        List<FixedMediaMaterials.FrameMaterial> copied = new java.util.ArrayList<>();
        for (FixedMediaMaterials.FrameMaterial frame : source.frames()) {
            requireBuildForCopy(claim);
            String key = "media/" + claim.mediaId + "/evidence-frames/" + UUID.randomUUID() + ".jpg";
            String url = objects.objectUrl(key);
            String token = lifecycle.reserveCandidate(claim.mediaId, claim.attemptId,
                    new MediaCleanupResource("OBJECT", url), Duration.ofMillis(LEASE_MS));
            try {
                requireBuildForCopy(claim);
            } catch (RuntimeException authorizationFailure) {
                // 复制 RPC 尚未开始，目标对象确定不存在，结算为已知空写入。
                try { lifecycle.settleCandidate(claim.mediaId, token, true); }
                catch (RuntimeException settleFailure) {
                    authorizationFailure.addSuppressed(settleFailure);
                    throw new ReuseTargetWriteUnknownException(authorizationFailure);
                }
                throw authorizationFailure;
            }
            try {
                objects.copyObject(frame.objectUrl(), key);
            } catch (RuntimeException failure) {
                boolean sourceUnavailable = MinioUtils.isMissingObjectFailure(failure)
                        || failure instanceof IllegalArgumentException;
                try { lifecycle.settleCandidate(claim.mediaId, token, sourceUnavailable); }
                catch (RuntimeException settleFailure) {
                    failure.addSuppressed(settleFailure);
                    throw new ReuseTargetWriteUnknownException(failure);
                }
                if (sourceUnavailable) throw new ReuseSourceUnavailableException(failure);
                throw new ReuseTargetWriteUnknownException(failure);
            }
            String actualDigest;
            try {
                actualDigest = readDigest(url);
            } catch (RuntimeException failure) {
                // copyObject 已返回成功，目标写入事实已知；读取/核验失败按材料失配回退。
                try { lifecycle.settleCandidate(claim.mediaId, token, true); }
                catch (RuntimeException settleFailure) {
                    failure.addSuppressed(settleFailure);
                    throw new ReuseTargetWriteUnknownException(failure);
                }
                throw new ReuseMaterialMismatchException(failure);
            }
            if (!frame.sha256().equalsIgnoreCase(actualDigest)) {
                RuntimeException mismatch = new IllegalStateException("REUSE_COPY_DIGEST_MISMATCH");
                try { lifecycle.settleCandidate(claim.mediaId, token, true); }
                catch (RuntimeException settleFailure) {
                    mismatch.addSuppressed(settleFailure);
                    throw new ReuseTargetWriteUnknownException(mismatch);
                }
                throw new ReuseMaterialMismatchException(mismatch);
            }
            try {
                lifecycle.settleCandidate(claim.mediaId, token, true);
            } catch (RuntimeException settlementFailure) {
                throw new ReuseTargetWriteUnknownException(settlementFailure);
            }
            copied.add(new FixedMediaMaterials.FrameMaterial(frame.timestampMs(), frame.sha256(),
                    frame.ocrText(), frame.ocrStatus(), url, "AVAILABLE", frame.precision()));
        }
        return List.copyOf(copied);
    }

    private void requireBuildForCopy(BuildClaim claim) {
        transactions.executeWithoutResult(status -> {
            requireActive(claim.mediaId);
            requireBuild(claim);
        });
    }

    private String readDigest(String fileUrl) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            HashingOutputStream sink = new HashingOutputStream(digest, MAX_FRAME_BYTES);
            objects.copyManagedFileTo(fileUrl, sink);
            if (sink.count == 0) throw new IllegalStateException("REUSE_COPY_EMPTY");
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private void registerCandidate(Long mediaId, FixedMediaMaterials.InputIdentity identity) {
        if (reuse == null || identity == null || identity.sourceSha256() == null
                || identity.sourceSha256().isBlank()) return;
        try {
            MediaFile row = media.selectById(mediaId);
            if (row != null) reuse.registerMaterial(row.getUserId(), identity.sourceSha256(), mediaId);
        } catch (RuntimeException unavailable) {
            // 提示登记失败只损失后续复用机会，不影响本次已提交的材料。
            log.warn("reuse_candidate_register_skipped mediaId={}", mediaId, unavailable);
        }
    }

    public void abandon(BuildClaim claim) {
        transactions.executeWithoutResult(status -> {
            MediaFile row = media.lockById(claim.mediaId);
            if (row == null) return;
            // 已采用的尝试永不因构建失败回收；删除媒体由生命周期独立回收。
            if (Objects.equals(row.getFixedMaterialsAttemptId(), claim.attemptId)) return;
            lifecycle.abandonCandidates(row, claim.attemptId);
            BuildState current = load(claim.mediaId, BUILD, BuildState.class);
            if (current != null && current.attemptId.equals(claim.attemptId)) checkpoints.delete(claim.mediaId, BUILD);
        });
    }

    private void requireBuild(BuildClaim claim) {
        if (!Objects.equals(claim.mediaId, claim.execution.mediaId)) throw unavailable("MATERIAL_BUILD_LOST");
        authorized(claim.execution);
        BuildState current = load(claim.mediaId, BUILD, BuildState.class);
        if (current == null || !Objects.equals(current.attemptId, claim.attemptId)
                || !Objects.equals(current.execution, claim.execution) || current.leaseUntil <= clock.millis())
            throw unavailable("MATERIAL_BUILD_LOST");
    }

    private static BusinessException materialsUnavailable() {
        return materialsUnavailable("MATERIALS_UNAVAILABLE", null);
    }

    private static BusinessException materialsUnavailable(String stage) {
        return materialsUnavailable(stage, null);
    }

    private static BusinessException materialsUnavailable(String stage, Throwable cause) {
        BusinessException failure = new BusinessException(ErrorCode.CONFLICT, "SOURCE_MATERIALS_UNAVAILABLE");
        failure.initCause(cause == null ? new IllegalStateException(stage)
                : new IllegalStateException(stage, cause));
        return failure;
    }

    /** 调用方已锁媒体时复用同一事务，避免另开事务等待自己持有的锁。 */
    void requireExecutionLocked(Execution execution) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("执行校验必须在媒体事务内");
        requireActive(execution.mediaId);
        authorized(execution);
    }

    private void authorized(Execution execution) {
        work.requireLocked(execution);
    }

    private com.example.server.entity.MediaFile requireActive(Long id) {
        var row = media.lockById(id);
        if (row == null || Boolean.TRUE.equals(row.getDeleted())) throw unavailable("MEDIA_UNAVAILABLE");
        return row;
    }

    private com.example.server.entity.MediaFile requireActiveRead(Long id) {
        var row = media.selectById(id);
        if (row == null || Boolean.TRUE.equals(row.getDeleted())) throw unavailable("MEDIA_UNAVAILABLE");
        return row;
    }

    private <T> T load(Long id, String key, Class<T> type) {
        String payload = checkpoints.findPayload(id, key);
        if (payload == null) return null;
        try { return json.readValue(payload, type); }
        catch (Exception error) { throw new MaterialCoordinationException("COORDINATION_STATE_UNAVAILABLE", error); }
    }

    private void save(Long id, String key, Object value) {
        try { checkpoints.upsert(id, key, "MATERIALS", json.writeValueAsString(value)); }
        catch (Exception error) { throw new MaterialCoordinationException("COORDINATION_WRITE_UNAVAILABLE", error); }
    }

    private static MaterialCoordinationException unavailable(String reason) {
        return new MaterialCoordinationException(reason);
    }

    public record Execution(Long mediaId, String scope, String admissionId, String executionId, long deadlineMs,
                            AnalysisBudgetPolicy policy) {
        public Execution(Long mediaId, String scope, String admissionId, String executionId, long deadlineMs) {
            this(mediaId, scope, admissionId, executionId, deadlineMs, null);
        }
    }
    public record BuildClaim(Long mediaId, String attemptId, Execution execution) { }
    private record BuildState(String attemptId, Execution execution, long leaseUntil) { }
    private record Manifest(String attemptId, String fingerprint, String objectName, String payloadSha256) { }
    private static String adoptionDiagnostic(FixedMediaMaterials.TextMaterial text) {
        if (text == null || "NONE".equals(text.kind())) return "未取得可用文本，已采用画面材料";
        if ("SUBTITLE".equals(text.kind())) return "已采用有效平台字幕";
        if (text.attempts() != null && !text.attempts().isEmpty()) return "平台字幕不可用，已采用语音转写";
        return "已采用语音转写";
    }

    private record Adoption(String kind, String language, String subtitleType, String precision, String diagnostic) { }

    public static class MaterialCoordinationException extends RuntimeException {
        public MaterialCoordinationException(String reason) { super(reason); }
        public MaterialCoordinationException(String reason, Throwable cause) { super(reason, cause); }
    }

    /** 当前消息携带的 admission 已不存在、已过期或已被新受理替换，重投不会改变结果。 */
    public static final class AuthorizationRejectedException extends MaterialCoordinationException {
        public AuthorizationRejectedException(String reason) { super(reason); }
    }

    /** 源媒体材料在复制完成前失效或不可读；复用候选必须放弃并改为本地处理。 */
    public static final class ReuseSourceUnavailableException extends MaterialCoordinationException {
        public ReuseSourceUnavailableException(Throwable cause) {
            super("REUSE_SOURCE_GONE", cause);
        }
    }

    /** 目标对象已写入但摘要不一致，候选无效且已知写入可由清理清除。 */
    public static final class ReuseMaterialMismatchException extends MaterialCoordinationException {
        public ReuseMaterialMismatchException(Throwable cause) {
            super("REUSE_MATERIAL_MISMATCH", cause);
        }
    }

    /** 目标对象写入或生命周期结算回执未知，不能回退为普通本地构建。 */
    public static final class ReuseTargetWriteUnknownException extends MaterialCoordinationException {
        public ReuseTargetWriteUnknownException(Throwable cause) {
            super("REUSE_TARGET_WRITE_UNKNOWN", cause);
        }
    }
}
