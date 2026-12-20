package com.example.server.service;

import com.example.server.dto.MediaCleanupManifest;
import com.example.server.dto.MediaCleanupResource;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.MediaFileMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Collection;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

@Service
public class MediaLifecycleService {
    private final MediaFileMapper mapper;
    private final TransactionTemplate transactions;
    private final TransactionTemplate resourceTransactions;
    private final ObjectMapper json;
    private final ZoneId dbZone;

    public MediaLifecycleService(MediaFileMapper mapper, PlatformTransactionManager manager, ObjectMapper json) {
        this(mapper, manager, json, "Asia/Shanghai");
    }

    @Autowired
    public MediaLifecycleService(MediaFileMapper mapper, PlatformTransactionManager manager, ObjectMapper json,
                                 @Value("${frameread.db.timezone:Asia/Shanghai}") String dbTimezone) {
        this.mapper = mapper;
        this.transactions = new TransactionTemplate(manager);
        this.resourceTransactions = new TransactionTemplate(manager);
        this.resourceTransactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.json = json;
        this.dbZone = ZoneId.of(dbTimezone);
    }

    public boolean isActive(Long mediaId) {
        if (mediaId == null) return false;
        MediaFile row = mapper.selectById(mediaId);
        return row != null && !Boolean.TRUE.equals(row.getDeleted());
    }

    public MediaFile requireActive(Long mediaId) {
        return active(mediaId == null ? null : mapper.selectById(mediaId));
    }

    public MediaFile requireOwned(Long mediaId, Long userId) {
        MediaFile row = requireActive(mediaId);
        requireOwner(row, userId);
        return row;
    }

    public MediaFile lockActive(Long mediaId) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("媒体写锁必须位于事务内");
        }
        return active(mediaId == null ? null : mapper.lockById(mediaId));
    }

    public <T> T withActiveMedia(Long mediaId, Supplier<T> write) {
        return transactions.execute(status -> {
            active(mediaId == null ? null : mapper.lockById(mediaId));
            return write.get();
        });
    }

    public void markDeleted(Long mediaId, Long userId, Collection<MediaCleanupResource> resources,
                            Runnable invalidateCheckpoints) {
        transactions.executeWithoutResult(status -> {
            MediaFile row = active(mapper.lockById(mediaId));
            requireOwner(row, userId);
            invalidateCheckpoints.run();
            MediaCleanupManifest manifest = manifest(row);
            for (MediaCleanupResource resource : resources) add(manifest, resource);
            LocalDateTime now = LocalDateTime.now(dbZone);
            row.setDeleted(true);
            row.setDeletedAt(now);
            row.setCleanupStatus("PENDING");
            row.setCleanupNextAt(now);
            save(row, manifest);
            mapper.clearDeletedPayload(mediaId);
        });
    }

    public void registerResource(Long mediaId, MediaCleanupResource resource) {
        withActiveMedia(mediaId, () -> {
            MediaFile row = active(mapper.lockById(mediaId));
            MediaCleanupManifest manifest = manifest(row);
            add(manifest, resource);
            save(row, manifest);
            return null;
        });
    }

    public String reserveResource(Long mediaId, MediaCleanupResource resource, Duration lease) {
        if (lease == null || lease.isNegative() || lease.isZero() || lease.compareTo(Duration.ofMinutes(5)) > 0) {
            throw new IllegalArgumentException("资源操作租约须在五分钟内");
        }
        return resourceTransactions.execute(status -> {
            MediaFile row = active(mapper.lockById(mediaId));
            MediaCleanupManifest manifest = manifest(row);
            MediaCleanupManifest.Item item = manifest.items.stream()
                    .filter(existing -> resource.equals(existing.resource) && existing.settled)
                    .findFirst().orElseGet(() -> append(manifest, resource));
            item.token = UUID.randomUUID().toString();
            item.settled = false;
            item.leaseUntil = System.currentTimeMillis() + lease.toMillis();
            item.done = false;
            save(row, manifest);
            return item.token;
        });
    }

    public void settleResource(Long mediaId, String token) {
        resourceTransactions.executeWithoutResult(status -> {
            MediaFile row = mapper.lockById(mediaId);
            if (row == null) throw new NoSuchElementException("文件不存在");
            MediaCleanupManifest manifest = manifest(row);
            MediaCleanupManifest.Item item = manifest.items.stream().filter(i -> Objects.equals(i.token, token))
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("资源租约不存在"));
            item.settled = true;
            item.done = false;
            item.claim = null;
            item.nextAt = 0;
            if (Boolean.TRUE.equals(row.getDeleted())) {
                if (!"EXHAUSTED".equals(row.getCleanupStatus())) row.setCleanupStatus("PENDING");
                row.setCleanupNextAt(LocalDateTime.now(dbZone));
            } else {
                // 已完成写入只需保留一条资源依据，在途 token 保持独立，不能被并发写覆盖。
                java.util.Iterator<MediaCleanupManifest.Item> iterator = manifest.items.iterator();
                while (iterator.hasNext()) {
                    MediaCleanupManifest.Item other = iterator.next();
                    if (other != item && other.settled && item.resource.equals(other.resource)) {
                        item.attempts = Math.addExact(item.attempts, other.attempts);
                        if (item.error == null) item.error = other.error;
                        iterator.remove();
                    }
                }
            }
            save(row, manifest);
        });
    }

    public String reserveCandidate(Long mediaId, String attemptId, MediaCleanupResource resource, Duration lease) {
        if (attemptId == null || attemptId.isBlank() || resource == null || lease == null || lease.isNegative()
                || lease.isZero() || lease.compareTo(Duration.ofMinutes(5)) > 0) {
            throw new IllegalArgumentException("候选资源必须有独立尝试和有界租约");
        }
        return resourceTransactions.execute(status -> {
            MediaFile row = active(mapper.lockById(mediaId));
            MediaCleanupManifest manifest = manifest(row);
            if (manifest.items.stream().anyMatch(i -> resource.equals(i.resource))) {
                throw new IllegalArgumentException("候选资源不能复用已有对象");
            }
            if (manifest.items.stream().anyMatch(i -> attemptId.equals(i.attemptId)
                    && !"CANDIDATE".equals(i.candidateState))) {
                throw new IllegalStateException("候选尝试已经结束");
            }
            MediaCleanupManifest.Item item = append(manifest, resource);
            item.attemptId = attemptId;
            item.candidateState = "CANDIDATE";
            item.settled = false;
            item.leaseUntil = System.currentTimeMillis() + lease.toMillis();
            item.attemptLeaseUntil = item.leaseUntil;
            schedule(row);
            save(row, manifest);
            return item.token;
        });
    }

    public void settleCandidate(Long mediaId, String token, boolean writeKnownSettled) {
        resourceTransactions.executeWithoutResult(status -> {
            MediaFile row = mapper.lockById(mediaId);
            if (row == null) throw new NoSuchElementException("文件不存在");
            MediaCleanupManifest manifest = manifest(row);
            MediaCleanupManifest.Item item = manifest.items.stream()
                    .filter(i -> Objects.equals(token, i.token) && i.attemptId != null).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("候选资源不存在"));
            if ("ADOPTED".equals(item.candidateState) || item.done) return;
            // 失败或超时没有证明远端写入停止；只能由明确成功或维护证据结算。
            if (writeKnownSettled) {
                item.settled = true;
                item.error = null;
                item.claim = null;
                item.nextAt = 0;
            } else if (!item.settled) {
                item.error = "OBJECT_WRITE_UNSETTLED";
            }
            schedule(row);
            save(row, manifest);
        });
    }

    public void abandonCandidates(Long mediaId, String attemptId) {
        transactions.executeWithoutResult(status -> {
            MediaFile row = mapper.lockById(mediaId);
            if (row != null) abandonCandidates(row, attemptId);
        });
    }

    void abandonCandidates(MediaFile row, String attemptId) {
        MediaCleanupManifest manifest = manifest(row);
        for (MediaCleanupManifest.Item item : manifest.items) {
            if (Objects.equals(attemptId, item.attemptId) && "CANDIDATE".equals(item.candidateState)) {
                item.candidateState = "ABANDONED";
            }
        }
        schedule(row);
        save(row, manifest);
    }

    void renewCandidates(MediaFile row, String attemptId, long leaseUntil) {
        MediaCleanupManifest manifest = manifest(row);
        for (MediaCleanupManifest.Item item : manifest.items) {
            if (Objects.equals(attemptId, item.attemptId)) {
                if (!"CANDIDATE".equals(item.candidateState)) throw new IllegalStateException("候选尝试已经结束");
                item.attemptLeaseUntil = leaseUntil;
            }
        }
        schedule(row);
        save(row, manifest);
    }

    void adoptCandidates(MediaFile row, String attemptId, java.util.Set<String> references) {
        MediaCleanupManifest manifest = manifest(row);
        java.util.Set<String> adopted = new java.util.HashSet<>();
        for (MediaCleanupManifest.Item item : manifest.items) {
            if (!Objects.equals(attemptId, item.attemptId)) continue;
            if (!references.contains(item.resource.reference())) {
                if ("CANDIDATE".equals(item.candidateState)) item.candidateState = "ABANDONED";
                continue;
            }
            if (!"CANDIDATE".equals(item.candidateState) || !item.settled || item.done || item.claim != null) {
                throw new IllegalStateException("候选资源尚未结算或已进入清理");
            }
            item.candidateState = "ADOPTED";
            adopted.add(item.resource.reference());
        }
        if (!adopted.containsAll(references)) throw new IllegalStateException("采用资源缺少本次候选依据");
        schedule(row);
        save(row, manifest);
    }

    /** 活媒体只退役准确代次，不触碰当前发布的其他资源。 */
    void retireVectorGeneration(MediaFile row, String reference) {
        MediaCleanupManifest manifest = manifest(row);
        for (MediaCleanupManifest.Item item : manifest.items) {
            if ("VECTOR_GENERATION".equals(item.resource.kind()) && reference.equals(item.resource.reference())
                    && "ADOPTED".equals(item.candidateState) && !item.done) {
                item.candidateState = "RETIRED";
                item.nextAt = 0;
            }
        }
        schedule(row);
        save(row, manifest);
    }

    private void schedule(MediaFile row) {
        // 新候选仍需调度；已耗尽条目的 attempts 保留，由清理器逐项拦截。
        row.setCleanupStatus("PENDING");
        row.setCleanupNextAt(LocalDateTime.now(dbZone));
    }

    public void writeRuntimeProjection(Long mediaId, Runnable action) {
        tryWriteRuntimeProjection(mediaId, action);
    }

    /** 与 {@link #writeRuntimeProjection} 相同，但告知调用方投影是否真的执行（媒体已被删除时不再执行）。 */
    public boolean tryWriteRuntimeProjection(Long mediaId, Runnable action) {
        String token;
        try {
            token = reserveResource(mediaId, new MediaCleanupResource("RUNTIME_REDIS", mediaId.toString()),
                    Duration.ofSeconds(30));
        } catch (NoSuchElementException deleted) {
            return false;
        }
        try {
            action.run();
            return true;
        } finally {
            settleResource(mediaId, token);
        }
    }

    MediaCleanupManifest manifest(MediaFile row) {
        try {
            return row.getCleanupManifest() == null ? new MediaCleanupManifest()
                    : json.readValue(row.getCleanupManifest(), MediaCleanupManifest.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("媒体清理清单损坏", e);
        }
    }

    void save(MediaFile row, MediaCleanupManifest manifest) {
        try {
            row.setCleanupManifest(json.writeValueAsString(manifest));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法保存媒体清理清单", e);
        }
        long version = row.getLifecycleVersion() == null ? 0 : row.getLifecycleVersion();
        if (mapper.saveLifecycle(row, version) != 1) throw new IllegalStateException("媒体生命周期并发更新");
        row.setLifecycleVersion(version + 1);
    }

    private MediaCleanupManifest.Item add(MediaCleanupManifest manifest, MediaCleanupResource resource) {
        for (MediaCleanupManifest.Item item : manifest.items) if (resource.equals(item.resource)) return item;
        return append(manifest, resource);
    }

    private MediaCleanupManifest.Item append(MediaCleanupManifest manifest, MediaCleanupResource resource) {
        MediaCleanupManifest.Item item = new MediaCleanupManifest.Item();
        item.resource = resource;
        item.token = UUID.randomUUID().toString();
        if ("RETAINED_UNKNOWN_OWNERSHIP".equals(resource.kind())) {
            item.done = true;
            item.error = "UNKNOWN_HISTORICAL_OWNERSHIP_RETAINED";
        }
        manifest.items.add(item);
        return item;
    }

    private MediaFile active(MediaFile row) {
        if (row == null || Boolean.TRUE.equals(row.getDeleted())) throw new NoSuchElementException("文件不存在");
        return row;
    }

    private void requireOwner(MediaFile row, Long userId) {
        if (userId == null || !Objects.equals(row.getUserId(), userId)) throw new SecurityException("无权访问该文件");
    }
}
