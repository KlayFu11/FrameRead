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
import com.example.server.utils.AnalysisTaskKeys;
import com.example.server.utils.MinioUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.Objects;
import java.util.UUID;

@Service
public class FixedMaterialStore {
    private static final long LEASE_MS = 120_000;
    private static final long RECOVERY_MS = 6 * 60 * 60 * 1000;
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

    @Autowired
    public FixedMaterialStore(MediaFileMapper media, AgentCheckpointMapper checkpoints,
                              MediaLifecycleService lifecycle, MinioUtils objects, ObjectMapper json,
                              PlatformTransactionManager manager) {
        this(media, checkpoints, lifecycle, objects, json, manager, Clock.systemUTC());
    }

    FixedMaterialStore(MediaFileMapper media, AgentCheckpointMapper checkpoints,
                       MediaLifecycleService lifecycle, MinioUtils objects, ObjectMapper json,
                       PlatformTransactionManager manager, Clock clock) {
        this.media = media; this.checkpoints = checkpoints; this.lifecycle = lifecycle;
        this.objects = objects; this.json = json; this.clock = clock;
        this.transactions = new TransactionTemplate(manager);
        this.transactions.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public String admit(Long mediaId, String goal, AnalysisMode mode) {
        return transactions.execute(status -> {
            requireActive(mediaId);
            String scope = scope(goal, mode);
            Authorization current = load(mediaId, scope, Authorization.class);
            long now = clock.millis();
            if (current != null && !current.finished && current.deadline > now) return current.admissionId;
            String admission = UUID.randomUUID().toString();
            save(mediaId, scope, new Authorization(admission, null, now + RECOVERY_MS, 0, false));
            return admission;
        });
    }

    public Execution claimExecution(Long mediaId, String goal, AnalysisMode mode, String admissionId) {
        return transactions.execute(status -> {
            requireActive(mediaId);
            String scope = scope(goal, mode);
            Authorization current = load(mediaId, scope, Authorization.class);
            long now = clock.millis();
            if (current == null || admissionId == null || !admissionId.equals(current.admissionId)
                    || current.deadline <= now) throw authorizationRejected("EXECUTION_NOT_ADMITTED");
            // 消费者可能在结果已持久化后收到同一消息的重复投递。已完成的受理
            // 不再签发新的 execution，但返回 null 让消费者读取并发布已保存结果。
            if (current.finished) return null;
            if (current.executionId != null && current.leaseUntil > now) throw unavailable("EXECUTION_BUSY");
            String execution = UUID.randomUUID().toString();
            save(mediaId, scope, new Authorization(admissionId, execution, current.deadline,
                    Math.min(current.deadline, now + LEASE_MS), false));
            return new Execution(mediaId, scope, admissionId, execution, current.deadline);
        });
    }

    /**
     * 确认一个空领取结果是否确实对应当前 admission 的已完成执行。
     *
     * <p>消费者只有在这个确认成功时才可以清理 active/attempts 投影；旧 admission
     * 或受理状态已被替换的消息必须原样 ACK，不能触碰后来任务的运行状态。</p>
     */
    public boolean isFinishedAdmission(Long mediaId, String goal, AnalysisMode mode, String admissionId) {
        return transactions.execute(status -> {
            requireActive(mediaId);
            Authorization current = load(mediaId, scope(goal, mode), Authorization.class);
            return current != null && admissionId != null && admissionId.equals(current.admissionId)
                    && current.finished && current.deadline > clock.millis();
        });
    }

    public void renewExecution(Execution execution) {
        transactions.executeWithoutResult(status -> {
            requireActive(execution.mediaId);
            Authorization current = authorized(execution);
            save(execution.mediaId, execution.scope, new Authorization(current.admissionId, current.executionId,
                    current.deadline, Math.min(current.deadline, clock.millis() + LEASE_MS), false));
        });
    }

    public void finishExecution(Execution execution) {
        transactions.executeWithoutResult(status -> {
            requireActive(execution.mediaId);
            Authorization current = authorized(execution);
            save(execution.mediaId, execution.scope, new Authorization(current.admissionId, current.executionId,
                    current.deadline, 0, true));
        });
    }

    public void releaseExecution(Execution execution) {
        transactions.executeWithoutResult(status -> {
            requireActive(execution.mediaId);
            Authorization current = authorized(execution);
            save(execution.mediaId, execution.scope, new Authorization(current.admissionId, null,
                    current.deadline, 0, false));
        });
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
        // 真源读取不得落入调用方旧事务的快照，也不消费 Redis 授权缓存。
        Manifest manifest = transactions.execute(status -> {
            MediaFile row = requireActive(mediaId);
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
            verifyAvailableFrames(result);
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

    private Authorization authorized(Execution execution) {
        Authorization current = load(execution.mediaId, execution.scope, Authorization.class);
        long now = clock.millis();
        if (current == null || current.finished || current.deadline <= now || current.leaseUntil <= now
                || !Objects.equals(current.admissionId, execution.admissionId)
                || !Objects.equals(current.executionId, execution.executionId)
                || current.deadline != execution.deadlineMs) throw unavailable("EXECUTION_LOST");
        return current;
    }

    private com.example.server.entity.MediaFile requireActive(Long id) {
        var row = media.lockById(id);
        if (row == null || Boolean.TRUE.equals(row.getDeleted())) throw unavailable("MEDIA_UNAVAILABLE");
        return row;
    }

    private String scope(String goal, AnalysisMode mode) {
        return "goal:" + AnalysisTaskKeys.goalDigest(goal, mode) + ":material-execution";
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

    private static AuthorizationRejectedException authorizationRejected(String reason) {
        return new AuthorizationRejectedException(reason);
    }

    public record Execution(Long mediaId, String scope, String admissionId, String executionId, long deadlineMs) { }
    public record BuildClaim(Long mediaId, String attemptId, Execution execution) { }
    private record Authorization(String admissionId, String executionId, long deadline, long leaseUntil, boolean finished) { }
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
}
