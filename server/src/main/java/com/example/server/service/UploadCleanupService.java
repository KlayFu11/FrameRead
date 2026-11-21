package com.example.server.service;

import com.example.server.config.UploadProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
public class UploadCleanupService {
    private static final Logger log = LoggerFactory.getLogger(UploadCleanupService.class);
    private final UploadSessionStore store;
    private final UploadObjectStore objects;
    private final UploadProperties properties;

    public UploadCleanupService(UploadSessionStore store, UploadObjectStore objects, UploadProperties properties) {
        this.store = store; this.objects = objects; this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${frameread.upload.scan-ms:5000}")
    public void scan() {
        for (String id : store.due()) {
            try { cleanupNow(id); }
            catch (RuntimeException error) { log.warn("upload_cleanup_scan_failed uploadId={} type={}", id, error.getClass().getSimpleName()); }
        }
    }

    public void cleanupNow(String id) {
        List<Claim> claims = store.locked(id, null, session -> {
            long now = UploadSessionStore.now();
            UploadState.advance(session, now);
            List<Claim> selected = new ArrayList<>();
            for (UploadLedger.Operation operation : session.ledger.getOperations().values()) {
                if (selected.size() >= properties.getResourceBatch()) break;
                if (operation.isAdopted() || operation.isCleanupDone() || operation.eligible(now) ||
                        operation.getAttempts() >= properties.getMaxAttempts() || operation.getNextAttempt() > now ||
                        (operation.getClaim() != null && operation.getClaimUntil() > now)) continue;
                if (UploadState.referenced(session, operation) && ("RECEIVING".equals(session.state) || "MERGING".equals(session.state))) continue;
                // 与发布共用会话锁，先永久废止资格，再释放锁做外部删除。
                operation.setValid(false);
                operation.setClaim(UUID.randomUUID().toString());
                operation.setClaimUntil(now + Math.max(60_000, properties.getLeaseMs()));
                operation.setAttempts(operation.getAttempts() + 1);
                boolean settled = "SETTLED".equals(operation.getWriteState()) || "NOT_STARTED".equals(operation.getWriteState());
                selected.add(new Claim(operation.getId(), operation.getKey(), operation.getClaim(), settled));
            }
            return selected;
        });
        for (Claim claim : claims) {
            String failure = null;
            try { objects.remove(claim.key); }
            catch (RuntimeException error) { failure = error.getClass().getSimpleName(); }
            String diagnostic = failure;
            store.locked(id, null, session -> {
                UploadLedger.Operation operation = session.ledger.getOperations().get(claim.operation);
                if (operation == null || !claim.token.equals(operation.getClaim())) return null;
                operation.setClaim(null);
                operation.setClaimUntil(0);
                // 删除后才结算的 PUT 可能重新生成对象，必须再执行一轮已知结算后的删除。
                if (diagnostic == null && claim.settled) {
                    operation.setCleanupDone(true);
                    operation.setError(null);
                } else {
                    operation.setError(diagnostic == null ? "REMOTE_WRITE_UNSETTLED" : diagnostic);
                    operation.setNextAttempt(UploadSessionStore.now() + properties.getRetryBaseMs() * (1L << Math.min(operation.getAttempts() - 1, 20)));
                }
                return null;
            });
        }
    }

    public int retryExhausted(String id) {
        return store.retryExhausted(id);
    }

    private record Claim(String operation, String key, String token, boolean settled) { }
}
