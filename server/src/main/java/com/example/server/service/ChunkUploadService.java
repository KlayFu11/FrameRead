package com.example.server.service;

import com.example.server.common.ErrorCode;
import com.example.server.config.UploadProperties;
import com.example.server.entity.MediaFile;
import com.example.server.exception.BusinessException;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

@Service
public class ChunkUploadService implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(ChunkUploadService.class);
    private static final int MAX_CHUNK_BYTES = 5 * 1024 * 1024;
    private static final Set<String> MERGE_SUFFIXES = Set.of(
            ".mp4", ".mov", ".mkv", ".avi", ".webm", ".m4v");
    private final UploadSessionStore store;
    private final UploadObjectStore objects;
    private final MediaService media;
    private final UploadProperties properties;
    private final UploadTempFiles temporary;
    private final ScheduledExecutorService heartbeats = Executors.newScheduledThreadPool(2, task -> {
        Thread thread = new Thread(task, "upload-heartbeat"); thread.setDaemon(true); return thread;
    });
    private final AtomicBoolean closed = new AtomicBoolean();

    public ChunkUploadService(UploadSessionStore store, UploadObjectStore objects,
                              MediaService media, UploadProperties properties) throws IOException {
        this.store = store; this.objects = objects; this.media = media; this.properties = properties;
        temporary = new UploadTempFiles(properties.getTempDirectory());
    }

    public String initialize(String filename, int totalChunks, Long userId) {
        authenticated(userId);
        String normalized = media.normalizeVideoFilename(filename);
        if (totalChunks < 1 || totalChunks > 410) throw new IllegalArgumentException("totalChunks must be between 1 and 410");
        return store.initialize(normalized, totalChunks, userId);
    }

    public UploadStatus status(String id, Long userId) {
        if (completed(id, userId) != null) return new UploadStatus(Set.of(), true);
        StatusDecision decision = store.locked(id, userId, session -> {
            UploadState.advance(session, UploadSessionStore.now());
            return new StatusDecision(session.state, new TreeSet<>(session.ledger.getParts().keySet()));
        });
        if ("COMPLETED".equals(decision.state)) { requireCompleted(id, userId); return new UploadStatus(Set.of(), true); }
        if ("CLOSED".equals(decision.state)) throw UploadSessionStore.unavailable();
        return new UploadStatus(decision.parts, false);
    }

    public Set<Integer> uploadedChunks(String id, Long userId) { return status(id, userId).indexes(); }

    public void uploadChunk(String id, int index, int totalChunks, MultipartFile chunk, Long userId) throws Exception {
        if (completed(id, userId) != null) return;
        if (chunk == null || chunk.isEmpty() || chunk.getSize() > MAX_CHUNK_BYTES) throw new IllegalArgumentException("chunk must contain between 1 byte and 5MB");
        byte[] content;
        try (InputStream input = chunk.getInputStream()) { content = input.readNBytes(MAX_CHUNK_BYTES + 1); }
        if (content.length == 0 || content.length > MAX_CHUNK_BYTES) throw new IllegalArgumentException("invalid chunk length");
        String hash = HexFormat.of().formatHex(digest("SHA-256").digest(content));
        Reservation reservation = store.locked(id, userId, session -> {
            long now = UploadSessionStore.now();
            UploadState.advance(session, now);
            if (totalChunks != session.totalChunks || index < 0 || index >= totalChunks) throw new IllegalArgumentException("invalid chunk index or totalChunks");
            if ("COMPLETED".equals(session.state)) return Reservation.bound();
            if ("CLOSED".equals(session.state)) return Reservation.error(ErrorCode.UPLOAD_SESSION_UNAVAILABLE);
            if ("MERGING".equals(session.state)) return Reservation.error(ErrorCode.UPLOAD_BUSY);
            UploadLedger.Part part = session.ledger.getParts().get(index);
            if (part != null) return part.length() == content.length && part.sha256().equals(hash) ? Reservation.repeated() : Reservation.error(ErrorCode.UPLOAD_CHUNK_CONFLICT);
            if (session.ledger.getOperations().values().stream().filter(op -> op.eligible(now) && "CHUNK".equals(op.getKind())).count() >= properties.getMaxWriters()) return Reservation.error(ErrorCode.UPLOAD_BUSY);
            return new Reservation(reserve(session, "CHUNK", index, now), null, false);
        });
        reject(reservation.error);
        if (reservation.completed) { requireCompleted(id, userId); return; }
        if (reservation.operation == null) return;
        UploadLedger.Operation operation = reservation.operation;
        boolean settled = false;
        try (Progress progress = new Progress(id, operation)) {
            startWrite(id, operation.getId(), "RECEIVING");
            objects.put(operation.getKey(), progress.input(new ByteArrayInputStream(content)), content.length, false);
            settled = true;
            ErrorCode result = store.locked(id, userId, session -> {
                UploadState.advance(session, UploadSessionStore.now());
                UploadLedger.Operation current = session.ledger.getOperations().get(operation.getId());
                current.setWriteState("SETTLED");
                boolean eligible = current.eligible(UploadSessionStore.now()) && "RECEIVING".equals(session.state);
                current.setValid(false);
                UploadLedger.Part winner = session.ledger.getParts().get(index);
                if (winner != null) return winner.length() == content.length && winner.sha256().equals(hash) ? null : ErrorCode.UPLOAD_CHUNK_CONFLICT;
                if (!eligible) return "CLOSED".equals(session.state) ? ErrorCode.UPLOAD_SESSION_UNAVAILABLE : ErrorCode.UPLOAD_BUSY;
                session.ledger.getParts().put(index, new UploadLedger.Part(current.getKey(), content.length, hash, current.getId()));
                session.expiresAt = UploadSessionStore.now() + properties.getIdleMs();
                return null;
            });
            reject(result);
        } catch (Exception error) { settleFailure(id, operation.getId(), settled, error); throw error; }
    }

    public MediaFile complete(String id, Long userId) throws Exception {
        MediaFile result = completeOrReplay(id, userId);
        media.invalidateUserList(userId);
        return result;
    }

    private MediaFile completeOrReplay(String id, Long userId) throws Exception {
        MediaFile existing = completed(id, userId);
        if (existing != null) return existing;
        MergeReservation reservation = store.locked(id, userId, session -> {
            long now = UploadSessionStore.now();
            UploadState.advance(session, now);
            if ("COMPLETED".equals(session.state)) return new MergeReservation(null, List.of(), null, true);
            if ("CLOSED".equals(session.state)) return new MergeReservation(null, List.of(), ErrorCode.UPLOAD_SESSION_UNAVAILABLE, false);
            if ("MERGING".equals(session.state)) return new MergeReservation(null, List.of(), ErrorCode.UPLOAD_BUSY, false);
            if (session.ledger.getParts().size() != session.totalChunks) return new MergeReservation(null, List.of(), ErrorCode.UPLOAD_INCOMPLETE, false);
            if (session.ledger.getOperations().values().stream().anyMatch(op -> op.eligible(now) && "CHUNK".equals(op.getKind()))) return new MergeReservation(null, List.of(), ErrorCode.UPLOAD_BUSY, false);
            UploadLedger.Operation operation = reserve(session, "MERGE", null, now);
            session.state = "MERGING";
            session.ledger.setMergeOperation(operation.getId());
            List<UploadLedger.Part> parts = java.util.stream.IntStream.range(0, session.totalChunks).mapToObj(i -> session.ledger.getParts().get(i)).toList();
            return new MergeReservation(operation, parts, null, false);
        });
        reject(reservation.error);
        if (reservation.completed) return requireCompleted(id, userId);
        UploadLedger.Operation operation = reservation.operation;
        Path local = null;
        boolean settled = false;
        try (Progress progress = new Progress(id, operation)) {
            local = temporary.create(id, operation.getId());
            MessageDigest md5 = digest("MD5");
            MessageDigest sha256 = digest("SHA-256");
            try (OutputStream file = Files.newOutputStream(local);
                 DigestOutputStream hashed = new DigestOutputStream(new DigestOutputStream(file, sha256), md5);
                 OutputStream output = progress.output(hashed)) {
                for (UploadLedger.Part part : reservation.parts) copyConfirmedPart(part, output);
            }
            startWrite(id, operation.getId(), "MERGING");
            try (InputStream input = Files.newInputStream(local)) { objects.put(operation.getKey(), progress.input(input), Files.size(local), true); }
            settled = true;
            String hash = HexFormat.of().formatHex(md5.digest());
            String sourceHash = HexFormat.of().formatHex(sha256.digest());
            Long mediaId = store.locked(id, userId, session -> {
                UploadState.advance(session, UploadSessionStore.now());
                UploadLedger.Operation current = session.ledger.getOperations().get(operation.getId());
                current.setWriteState("SETTLED");
                if (!current.eligible(UploadSessionStore.now()) || !"MERGING".equals(session.state) || !operation.getId().equals(session.ledger.getMergeOperation())) { current.setValid(false); return null; }
                MediaFile row = store.insertMedia(session, objects.url(current.getKey()), hash, sourceHash);
                current.setAdopted(true);
                session.ledger.getOperations().values().forEach(op -> op.setValid(false));
                session.state = "COMPLETED";
                return row.getId();
            });
            if (mediaId == null) {
                MediaFile binding = completed(id, userId);
                if (binding != null) return binding;
                throw UploadSessionStore.busy();
            }
            MediaFile result = media.requireOwnedMedia(mediaId, userId);
            media.rememberContentHash(result.getId(), hash);
            return result;
        } catch (Exception error) {
            settleFailure(id, operation.getId(), settled, error);
            // 提交响应丢失时回查持久绑定；数据库不可查时保留候选，绝不直接删除。
            try { MediaFile binding = completed(id, userId); if (binding != null) return binding; }
            catch (RuntimeException lookup) { error.addSuppressed(lookup); }
            throw error;
        } finally {
            if (local != null) try { Files.deleteIfExists(local); }
            catch (IOException error) { log.warn("upload_temp_cleanup_failed uploadId={} type={}", id, error.getClass().getSimpleName()); }
        }
    }

    private UploadLedger.Operation reserve(UploadSessionStore.Session session, String kind, Integer index, long now) {
        UploadLedger.Operation operation = new UploadLedger.Operation();
        operation.setId(UUID.randomUUID().toString()); operation.setKind(kind); operation.setChunkIndex(index);
        operation.setKey("chunk-uploads/" + session.id + "/" + operation.getId()
                + ("MERGE".equals(kind) ? mergedSuffix(session.filename) : ".part"));
        operation.setDeadline(now + ("MERGE".equals(kind) ? properties.getMergeOperationMs() : properties.getChunkOperationMs()));
        operation.setLeaseUntil(Math.min(operation.getDeadline(), now + properties.getLeaseMs()));
        session.ledger.getOperations().put(operation.getId(), operation);
        return operation;
    }

    private static String mergedSuffix(String filename) {
        if (filename == null) return ".mp4";
        int dot = filename.lastIndexOf('.');
        if (dot < 0) return ".mp4";
        String suffix = filename.substring(dot).toLowerCase(java.util.Locale.ROOT);
        return MERGE_SUFFIXES.contains(suffix) ? suffix : ".mp4";
    }

    private void copyConfirmedPart(UploadLedger.Part part, OutputStream target) throws Exception {
        MessageDigest sha256 = digest("SHA-256");
        AtomicLong length = new AtomicLong();
        OutputStream checked = new FilterOutputStream(new DigestOutputStream(target, sha256)) {
            @Override public void write(byte[] buffer, int offset, int count) throws IOException { out.write(buffer, offset, count); length.addAndGet(count); }
            @Override public void write(int value) throws IOException { out.write(value); length.incrementAndGet(); }
        };
        objects.copyTo(part.key(), checked);
        if (length.get() != part.length() || !HexFormat.of().formatHex(sha256.digest()).equals(part.sha256())) {
            throw new IOException("Stored upload part does not match its confirmed digest");
        }
    }

    private void startWrite(String id, String token, String state) {
        boolean started = store.locked(id, null, session -> {
            UploadState.advance(session, UploadSessionStore.now());
            UploadLedger.Operation operation = session.ledger.getOperations().get(token);
            if (!state.equals(session.state) || !operation.eligible(UploadSessionStore.now())) return false;
            operation.setWriteState("IN_FLIGHT"); return true;
        });
        if (!started) throw UploadSessionStore.busy();
    }

    private void settleFailure(String id, String token, boolean settled, Exception error) {
        try {
            store.locked(id, null, session -> {
                UploadLedger.Operation operation = session.ledger.getOperations().get(token);
                if (settled) operation.setWriteState("SETTLED");
                else if ("IN_FLIGHT".equals(operation.getWriteState())) operation.setWriteState("UNKNOWN");
                operation.setValid(false);
                if ("MERGING".equals(session.state) && token.equals(session.ledger.getMergeOperation())) { session.state = "RECEIVING"; session.ledger.setMergeOperation(null); }
                operation.setError(error.getClass().getSimpleName());
                UploadState.advance(session, UploadSessionStore.now()); return null;
            });
        } catch (RuntimeException diagnostic) {
            error.addSuppressed(diagnostic);
            log.warn("upload_settlement_pending uploadId={} operationId={} type={}", id, token, diagnostic.getClass().getSimpleName());
        }
    }

    private MediaFile completed(String id, Long userId) {
        authenticated(userId);
        MediaFile binding = store.binding(id);
        return binding == null ? null : media.requireOwnedMedia(binding.getId(), userId);
    }
    private MediaFile requireCompleted(String id, Long userId) {
        MediaFile binding = completed(id, userId);
        if (binding == null) throw new IllegalStateException("Completed upload binding is missing"); return binding;
    }
    private static void authenticated(Long userId) { if (userId == null) throw new SecurityException("missing authenticated user"); }
    private static void reject(ErrorCode code) {
        if (code != null) throw new BusinessException(code, switch (code) {
            case UPLOAD_SESSION_UNAVAILABLE -> "上传会话不存在或已关闭";
            case UPLOAD_CHUNK_CONFLICT -> "同一分片已确认不同内容";
            case UPLOAD_INCOMPLETE -> "分片尚未全部上传完成";
            default -> "上传正在处理中，请稍后重试";
        });
    }
    private static MessageDigest digest(String algorithm) {
        try { return MessageDigest.getInstance(algorithm); }
        catch (NoSuchAlgorithmException error) { throw new IllegalStateException(algorithm + " is unavailable", error); }
    }
    @Override @PreDestroy public void close() throws IOException {
        if (!closed.compareAndSet(false, true)) return;
        heartbeats.shutdownNow(); temporary.close();
    }

    public record UploadStatus(Set<Integer> indexes, boolean completed) { }
    private record StatusDecision(String state, Set<Integer> parts) { }
    private record Reservation(UploadLedger.Operation operation, ErrorCode error, boolean completed) {
        static Reservation bound() { return new Reservation(null, null, true); }
        static Reservation repeated() { return new Reservation(null, null, false); }
        static Reservation error(ErrorCode code) { return new Reservation(null, code, false); }
    }
    private record MergeReservation(UploadLedger.Operation operation, List<UploadLedger.Part> parts, ErrorCode error, boolean completed) { }

    private final class Progress implements AutoCloseable {
        private final UploadLedger.Operation operation;
        private final AtomicLong bytes = new AtomicLong();
        private final AtomicBoolean active = new AtomicBoolean(true);
        private final ScheduledFuture<?> heartbeat;
        private long observed;

        Progress(String id, UploadLedger.Operation operation) {
            this.operation = operation;
            heartbeat = heartbeats.scheduleWithFixedDelay(() -> {
                try {
                    long current = bytes.get();
                    boolean valid = store.locked(id, null, session -> {
                        UploadState.advance(session, UploadSessionStore.now());
                        UploadLedger.Operation row = session.ledger.getOperations().get(operation.getId());
                        if (!row.eligible(UploadSessionStore.now())) return false;
                        row.setLeaseUntil(Math.min(row.getDeadline(), UploadSessionStore.now() + properties.getLeaseMs()));
                        if ("MERGE".equals(row.getKind()) && current > observed) session.expiresAt = UploadSessionStore.now() + properties.getIdleMs();
                        return true;
                    });
                    observed = current;
                    if (!valid) active.set(false);
                } catch (RuntimeException error) {
                    active.set(false);
                    log.warn("upload_heartbeat_failed uploadId={} type={}", id, error.getClass().getSimpleName());
                }
            }, properties.getHeartbeatMs(), properties.getHeartbeatMs(), TimeUnit.MILLISECONDS);
        }
        void transferred(int count) throws IOException {
            if (!active.get() || UploadSessionStore.now() >= operation.getDeadline()) throw new IOException("Upload operation lost its eligibility");
            if (count > 0) bytes.addAndGet(count);
        }
        InputStream input(InputStream source) {
            return new FilterInputStream(source) {
                @Override public int read(byte[] buffer, int offset, int length) throws IOException { transferred(0); int count = in.read(buffer, offset, length); transferred(count); return count; }
                @Override public int read() throws IOException { transferred(0); int value = in.read(); transferred(value < 0 ? 0 : 1); return value; }
            };
        }
        OutputStream output(OutputStream target) {
            return new FilterOutputStream(target) {
                @Override public void write(byte[] buffer, int offset, int length) throws IOException { transferred(length); out.write(buffer, offset, length); }
                @Override public void write(int value) throws IOException { transferred(1); out.write(value); }
            };
        }
        @Override public void close() { active.set(false); heartbeat.cancel(false); }
    }
}
