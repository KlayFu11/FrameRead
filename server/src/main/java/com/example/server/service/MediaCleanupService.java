package com.example.server.service;

import com.example.server.dto.MediaCleanupManifest;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.MediaFileMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.example.server.config.DatabaseClockConfig.DEFAULT_CLOCK;

@Service
@EnableScheduling
public class MediaCleanupService {
    private static final Logger log = LoggerFactory.getLogger(MediaCleanupService.class);
    private final MediaFileMapper mapper;
    private final MediaLifecycleService lifecycle;
    private final TransactionTemplate transactions;
    private final Map<String, MediaCleanupHandler> handlers;
    private final int maxAttempts;
    private final long baseDelayMs;
    private final Clock databaseClock;
    private static final long CLAIM_MS = 120_000;

    @Autowired
    public MediaCleanupService(MediaFileMapper mapper, MediaLifecycleService lifecycle,
                               PlatformTransactionManager manager, List<MediaCleanupHandler> handlers,
                               @Value("${frameread.cleanup.max-attempts:5}") int maxAttempts,
                               @Value("${frameread.cleanup.base-delay-ms:1000}") long baseDelayMs,
                               Clock databaseClock) {
        if (maxAttempts < 1 || maxAttempts > 20 || baseDelayMs < 1 || baseDelayMs > 60_000) {
            throw new IllegalArgumentException("媒体清理重试参数无效");
        }
        this.mapper = mapper;
        this.lifecycle = lifecycle;
        this.transactions = new TransactionTemplate(manager);
        this.handlers = handlers.stream().collect(Collectors.toMap(MediaCleanupHandler::kind, Function.identity()));
        this.maxAttempts = maxAttempts;
        this.baseDelayMs = baseDelayMs;
        this.databaseClock = databaseClock;
    }

    /** 兼容既有单元测试的 6 参构造器，默认与数据库会话时区一致。 */
    public MediaCleanupService(MediaFileMapper mapper, MediaLifecycleService lifecycle,
                               PlatformTransactionManager manager, List<MediaCleanupHandler> handlers,
                               int maxAttempts, long baseDelayMs) {
        this(mapper, lifecycle, manager, handlers, maxAttempts, baseDelayMs, DEFAULT_CLOCK);
    }

    @Scheduled(fixedDelayString = "${frameread.cleanup.scan-delay-ms:5000}")
    public void scan() {
        for (Long mediaId : mapper.findCleanupDue(LocalDateTime.now(databaseClock), 20)) {
            try {
                cleanupNow(mediaId);
            } catch (RuntimeException e) {
                log.error("media_cleanup_scan_failed mediaId={} type={}", mediaId, e.getClass().getSimpleName());
            }
        }
    }

    public void cleanupNow(Long mediaId) {
        MediaFile snapshot = mapper.selectTombstone(mediaId);
        if (snapshot == null || !"PENDING".equals(snapshot.getCleanupStatus())) return;
        for (MediaCleanupManifest.Item item : lifecycle.manifest(snapshot).items) {
            Claim claim = claim(mediaId, item.token);
            if (claim == null) continue;
            String error = null;
            try {
                MediaCleanupHandler handler = handlers.get(claim.kind);
                if (handler == null) throw new IllegalStateException("MissingCleanupHandler");
                handler.clean(mediaId, claim.reference);
                if (claim.candidate && handler instanceof ObjectMediaCleanupHandler objectHandler)
                    objectHandler.confirmAbsent(claim.reference);
            } catch (RuntimeException e) {
                // 外部异常可能带签名 URL 或连接信息，持久诊断只保存异常类型与根因类型。
                Throwable root = e;
                while (root.getCause() != null && root.getCause() != root) root = root.getCause();
                error = e.getClass().getSimpleName() + ":" + root.getClass().getSimpleName();
            }
            complete(mediaId, claim, error);
        }
        refresh(mediaId);
    }

    public void retryExhausted(Long mediaId) {
        transactions.executeWithoutResult(status -> {
            MediaFile row = mapper.lockById(mediaId);
            if (row == null || (!Boolean.TRUE.equals(row.getDeleted()) && lifecycle.manifest(row).items.stream()
                    .noneMatch(i -> i.attemptId != null))) throw new NoSuchElementException("待清理媒体不存在");
            if (!"EXHAUSTED".equals(row.getCleanupStatus()) && !"UNSETTLED".equals(row.getCleanupStatus()))
                throw new IllegalStateException("仅允许重试耗尽或未结算的清理");
            MediaCleanupManifest manifest = lifecycle.manifest(row);
            for (MediaCleanupManifest.Item item : manifest.items) {
                if (!item.done && eligible(row, item, databaseClock.millis())) {
                    item.attempts = 0;
                    item.nextAt = 0;
                    item.claim = null;
                }
            }
            row.setCleanupStatus("PENDING");
            row.setCleanupNextAt(LocalDateTime.now(databaseClock));
            lifecycle.save(row, manifest);
        });
    }

    private Claim claim(Long mediaId, String token) {
        return transactions.execute(status -> {
            MediaFile row = mapper.lockById(mediaId);
            if (row == null || !"PENDING".equals(row.getCleanupStatus())) return null;
            MediaCleanupManifest manifest = lifecycle.manifest(row);
            MediaCleanupManifest.Item item = find(manifest, token);
            long now = databaseClock.millis();
            if (item == null || !eligible(row, item, now) || item.done || item.attempts >= maxAttempts || item.nextAt > now
                    || (item.attemptId != null && !item.settled)
                    || (!item.settled && item.leaseUntil > now)) return null;
            if (item.attemptId != null && !"ADOPTED".equals(item.candidateState)) item.candidateState = "ABANDONED";
            item.attempts++;
            item.claim = UUID.randomUUID().toString();
            item.nextAt = now + CLAIM_MS;
            lifecycle.save(row, manifest);
            return new Claim(item.token, item.claim, item.resource.kind(), item.resource.reference(), item.attemptId != null);
        });
    }

    private void complete(Long mediaId, Claim claim, String error) {
        transactions.executeWithoutResult(status -> {
            MediaFile row = mapper.lockById(mediaId);
            if (row == null) return;
            MediaCleanupManifest manifest = lifecycle.manifest(row);
            MediaCleanupManifest.Item item = find(manifest, claim.token);
            if (item == null || !Objects.equals(item.claim, claim.claim)) return;
            item.claim = null;
            item.done = error == null;
            item.error = error;
            item.nextAt = databaseClock.millis() + Math.min(60_000, baseDelayMs * (1L << Math.min(item.attempts - 1, 16)));
            lifecycle.save(row, manifest);
        });
    }

    private void refresh(Long mediaId) {
        transactions.executeWithoutResult(status -> {
            MediaFile row = mapper.lockById(mediaId);
            if (row == null || !"PENDING".equals(row.getCleanupStatus())) return;
            MediaCleanupManifest manifest = lifecycle.manifest(row);
            long now = databaseClock.millis();
            long due = Long.MAX_VALUE;
            boolean pending = false;
            boolean exhausted = false;
            boolean unsettled = false;
            for (MediaCleanupManifest.Item item : manifest.items) {
                if (item.done) continue;
                if (!eligible(row, item, now)) {
                    if ("CANDIDATE".equals(item.candidateState)) {
                        pending = true;
                        due = Math.min(due, item.attemptLeaseUntil);
                    }
                    continue;
                }
                if (item.attemptId != null && !item.settled) {
                    item.candidateState = "ABANDONED";
                    item.error = "OBJECT_WRITE_UNSETTLED";
                    unsettled = true;
                    continue;
                }
                if (item.attempts >= maxAttempts && (item.claim == null || item.nextAt <= now)) {
                    exhausted = true;
                } else {
                    pending = true;
                    due = Math.min(due, Math.max(item.nextAt, item.settled ? 0 : item.leaseUntil));
                }
            }
            row.setCleanupStatus(pending ? "PENDING" : exhausted ? "EXHAUSTED" : unsettled ? "UNSETTLED" : "DONE");
            row.setCleanupNextAt(pending ? LocalDateTime.ofInstant(
                    Instant.ofEpochMilli(Math.max(due, now)), databaseClock.getZone()) : null);
            lifecycle.save(row, manifest);
            if ("EXHAUSTED".equals(row.getCleanupStatus())) {
                log.error("media_cleanup_exhausted mediaId={} action=local_cleanup_retry_required", mediaId);
            }
        });
    }

    private MediaCleanupManifest.Item find(MediaCleanupManifest manifest, String token) {
        return manifest.items.stream().filter(item -> Objects.equals(item.token, token)).findFirst().orElse(null);
    }

    private boolean eligible(MediaFile row, MediaCleanupManifest.Item item, long now) {
        return Boolean.TRUE.equals(row.getDeleted()) || (item.attemptId != null
                && ("ABANDONED".equals(item.candidateState) || "RETIRED".equals(item.candidateState)
                || ("CANDIDATE".equals(item.candidateState) && item.attemptLeaseUntil <= now)));
    }

    private record Claim(String token, String claim, String kind, String reference, boolean candidate) { }
}
