package com.example.server.service;

import com.example.server.config.UrlImportProperties;
import com.example.server.service.source.SourceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.FileVisitResult;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.UUID;

@Service
public class UrlImportCleanupService {
    private static final Logger log = LoggerFactory.getLogger(UrlImportCleanupService.class);
    private final UrlImportStore store;
    private final UrlImportObjectStore objects;
    private final SourceService source;
    private final UrlImportProperties properties;

    public UrlImportCleanupService(UrlImportStore store, UrlImportObjectStore objects, SourceService source,
                                   UrlImportProperties properties) {
        this.store = store; this.objects = objects; this.source = source; this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${frameread.url-import.cleanup-scan-ms:30000}")
    public void scan() {
        try {
            for (String id : store.due()) {
                try { cleanupNow(id); }
                catch (RuntimeException error) { log.warn("url_import_cleanup_scan_failed id={} type={}", id, error.getClass().getSimpleName()); }
            }
        } catch (RuntimeException error) {
            log.warn("url_import_cleanup_database_unavailable type={}", error.getClass().getSimpleName());
        }
    }

    public void cleanupNow(String id) {
        Claim claim = store.locked(id, row -> {
            long now = System.currentTimeMillis();
            if ("PREPARING".equals(row.state)) {
                if (row.deadline > now) return null;
                row.state = "CLOSED";
            }
            UrlImportStore.Ledger ledger = row.ledger;
            if (ledger.claim != null && ledger.claimUntil > now) return null;
            boolean local = !ledger.localDone && ledger.localAttempts < properties.getMaxAttempts() && ledger.localNext <= now;
            boolean object = !ledger.objectDone && !"NONE".equals(ledger.objectState) && !"ADOPTED".equals(ledger.objectState) &&
                    ledger.objectAttempts < properties.getMaxAttempts() && ledger.objectNext <= now;
            if (!local && !object) return null;
            String token = UUID.randomUUID().toString();
            ledger.claim = token; ledger.claimUntil = now + properties.getCleanupClaimMs();
            if (local) ledger.localAttempts++;
            if (object) ledger.objectAttempts++;
            return new Claim(token, row, local, object);
        });
        if (claim == null) return;
        boolean treeStopped = claim.row.ledger.treeStopped;
        boolean localDone = false, objectDone = false;
        String localReason = null, objectReason = null;
        if (claim.local) {
            try {
                if (!properties.getHostId().equals(claim.row.hostId)) throw new IOException("LOCAL_HOST_UNAVAILABLE");
                boolean writerActive = objects.isActive(claim.row.objectKey);
                boolean otherOwnerAlive = !store.instance().equals(claim.row.ownerInstance) && ownerAlive(claim.row.ledger);
                if (!treeStopped && !otherOwnerAlive) treeStopped = source.executionSettled(store.directory(claim.row));
                if (!treeStopped || writerActive || otherOwnerAlive) throw new IOException("PHYSICAL_EXECUTION_UNSETTLED");
                deleteDirectory(store.directory(claim.row));
                localDone = true;
            } catch (Exception error) {
                localReason = reason(error, "LOCAL_CLEANUP_FAILED");
                recordFailure(id, "local", error);
            }
        }
        if (claim.object) {
            try {
                if (!"SETTLED".equals(claim.row.ledger.objectState)) throw new IOException("OBJECT_WRITE_UNSETTLED");
                objects.remove(claim.row.objectKey);
                objectDone = true;
            } catch (Exception error) {
                objectReason = reason(error, "OBJECT_CLEANUP_FAILED");
                recordFailure(id, "object", error);
            }
        }
        boolean stopped = treeStopped, localResult = localDone, objectResult = objectDone;
        String localFailure = localReason, objectFailure = objectReason;
        store.locked(id, row -> {
            UrlImportStore.Ledger ledger = row.ledger;
            if (!claim.token.equals(ledger.claim)) return null;
            if (stopped) ledger.treeStopped = true;
            if (claim.local) {
                ledger.localDone = localResult;
                ledger.localReason = localFailure;
                ledger.localNext = next(ledger.localAttempts);
            }
            if (claim.object && !"ADOPTED".equals(ledger.objectState)) {
                ledger.objectDone = objectResult;
                ledger.objectReason = objectFailure;
                ledger.objectNext = next(ledger.objectAttempts);
            }
            ledger.claim = null; ledger.claimUntil = 0;
            return null;
        });
    }

    private long next(int attempts) {
        return System.currentTimeMillis() + properties.getRetryBaseMs() * (1L << Math.min(3, Math.max(0, attempts - 1)));
    }

    private static boolean ownerAlive(UrlImportStore.Ledger ledger) {
        ProcessHandle owner = ProcessHandle.of(ledger.ownerPid).filter(ProcessHandle::isAlive).orElse(null);
        if (owner == null) return false;
        if (ledger.ownerBootId != null || ledger.ownerStartTicks != 0) {
            // owner 仍被内核确认存活但身份读取暂时不可用时，必须暂停清理，不能删除活跃目录。
            return ProcessIdentity.matchesOrUnavailable(ledger.ownerBootId, ledger.ownerStartTicks,
                    ProcessIdentity.forPid(ledger.ownerPid));
        }
        // Windows 和旧 ledger 保留 epoch 回退；无法读取时也保守阻塞清理。
        return owner.info().startInstant()
                .map(start -> start.toEpochMilli() == ledger.ownerStarted).orElse(true);
    }

    private static String reason(Exception error, String fallback) {
        String value = error.getMessage();
        return value != null && value.matches("[A-Z_]{1,64}") ? value : fallback;
    }

    private static void recordFailure(String id, String resource, Exception error) {
        Throwable root = error;
        for (int depth = 0; depth < 16 && root.getCause() != null && root.getCause() != root; depth++) root = root.getCause();
        log.warn("url_import_cleanup_pending id={} resource={} type={} root_type={}", id, resource,
                error.getClass().getSimpleName(), root.getClass().getSimpleName());
    }

    private static void deleteDirectory(Path directory) throws IOException {
        if (!Files.exists(directory)) return;
        Files.walkFileTree(directory, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                if (failure != null) throw failure;
                Files.delete(dir); return FileVisitResult.CONTINUE;
            }
        });
    }

    private record Claim(String token, UrlImportStore.Preparation row, boolean local, boolean object) { }
}
