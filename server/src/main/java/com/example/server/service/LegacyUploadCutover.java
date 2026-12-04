package com.example.server.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/** 仅供排空旧写入后的本地切换；不删除 Redis，也不猜测未登记对象的归属。 */
public final class LegacyUploadCutover {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;
    private final UploadObjectStore objects;

    public LegacyUploadCutover(JdbcTemplate jdbc, PlatformTransactionManager manager,
                               ObjectMapper json, UploadObjectStore objects) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(manager);
        this.json = json;
        this.objects = objects;
    }

    public record Snapshot(String uploadId, long userId, String filename, int totalChunks,
                           Long mediaId, Set<Integer> parts, long expiresAt) {
        public Snapshot {
            UploadSessionStore.validateId(uploadId);
            if (!UUID.fromString(uploadId).toString().equals(uploadId) || userId <= 0 || filename == null ||
                    filename.isBlank() || filename.length() > 255 || totalChunks < 1 || totalChunks > 410 ||
                    (mediaId != null && mediaId <= 0)) throw new IllegalArgumentException("Untrusted legacy metadata");
            parts = Set.copyOf(parts);
            if (parts.stream().anyMatch(i -> i < 0 || i >= totalChunks))
                throw new IllegalArgumentException("Invalid legacy part index");
        }
    }

    public String completed(Snapshot snapshot, boolean apply) {
        if (snapshot.mediaId() == null) throw new IllegalArgumentException("Completed receipt required");
        return transactions.execute(status -> {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT id,user_id,filename,upload_id,upload_total_chunks FROM media_files WHERE id=? FOR UPDATE",
                    snapshot.mediaId());
            if (rows.size() != 1) throw new IllegalArgumentException("Receipt media missing");
            Map<String, Object> row = rows.getFirst();
            requireIdentity(snapshot, row);
            Object binding = row.get("upload_id");
            if (binding != null) {
                if (!snapshot.uploadId().equals(binding) || !Objects.equals(snapshot.totalChunks(), row.get("upload_total_chunks")))
                    throw new IllegalArgumentException("Conflicting completed binding");
                return "ALREADY_BOUND";
            }
            if (row.get("upload_total_chunks") != null || jdbc.queryForObject(
                    "SELECT COUNT(*) FROM media_files WHERE upload_id=?", Integer.class, snapshot.uploadId()) != 0 ||
                    jdbc.queryForObject("SELECT COUNT(*) FROM upload_sessions WHERE upload_id=?", Integer.class, snapshot.uploadId()) != 0)
                throw new IllegalArgumentException("Conflicting durable upload identity");
            if (!apply) return "VERIFIED_COMPLETED";
            // 包含墓碑：最终绑定与逻辑删除互不覆盖，重放不会复活媒体。
            if (jdbc.update("UPDATE media_files SET upload_id=?,upload_total_chunks=?,lifecycle_version=lifecycle_version+1 " +
                            "WHERE id=? AND upload_id IS NULL AND upload_total_chunks IS NULL",
                    snapshot.uploadId(), snapshot.totalChunks(), snapshot.mediaId()) != 1)
                throw new IllegalStateException("Legacy binding lost race");
            return "BOUND";
        });
    }

    public String unfinished(Snapshot snapshot, boolean oldWritersDrained) throws Exception {
        if (!oldWritersDrained) throw new IllegalArgumentException("Stop and drain legacy writers before cutover");
        if (snapshot.mediaId() != null) throw new IllegalArgumentException("Use completed receipt backfill");
        if (existing(snapshot)) return "ALREADY_DURABLE";
        requireLive(snapshot);
        UploadLedger ledger = new UploadLedger();
        for (int index : new TreeSet<>(snapshot.parts())) {
            String key = "chunk-uploads/" + snapshot.uploadId() + "/part-" + index;
            DigestSink sink = new DigestSink();
            objects.copyTo(key, sink);
            if (sink.length == 0) throw new IllegalArgumentException("Empty legacy part");
            String operationId = "legacy-part-" + index;
            UploadLedger.Operation operation = new UploadLedger.Operation();
            operation.setId(operationId);
            operation.setKey(key);
            operation.setKind("CHUNK");
            operation.setChunkIndex(index);
            operation.setValid(false);
            operation.setWriteState("SETTLED");
            ledger.getOperations().put(operationId, operation);
            ledger.getParts().put(index, new UploadLedger.Part(key, sink.length,
                    HexFormat.of().formatHex(sink.digest.digest()), operationId));
        }
        return transactions.execute(status -> {
            if (existing(snapshot)) return "ALREADY_DURABLE";
            requireLive(snapshot);
            // 直接接管已排空的旧对象；完整确认台账一次提交，不暴露半迁移会话。
            jdbc.update("INSERT INTO upload_sessions(upload_id,user_id,filename,total_chunks,state,expires_at,next_scan_at,ledger) " +
                            "VALUES(?,?,?,?,'RECEIVING',?,?,?)", snapshot.uploadId(), snapshot.userId(), snapshot.filename(),
                    snapshot.totalChunks(), snapshot.expiresAt(), snapshot.expiresAt(), encode(ledger));
            return "IMPORTED";
        });
    }

    private boolean existing(Snapshot snapshot) {
        List<Map<String, Object>> sessions = jdbc.queryForList(
                "SELECT user_id,filename,total_chunks FROM upload_sessions WHERE upload_id=?", snapshot.uploadId());
        if (!sessions.isEmpty()) {
            requireIdentity(snapshot, sessions.getFirst());
            if (!Objects.equals(snapshot.totalChunks(), sessions.getFirst().get("total_chunks")))
                throw new IllegalArgumentException("Conflicting session chunk count");
            return true;
        }
        List<Map<String, Object>> media = jdbc.queryForList(
                "SELECT user_id,filename,upload_total_chunks FROM media_files WHERE upload_id=?", snapshot.uploadId());
        if (!media.isEmpty()) {
            requireIdentity(snapshot, media.getFirst());
            if (!Objects.equals(snapshot.totalChunks(), media.getFirst().get("upload_total_chunks")))
                throw new IllegalArgumentException("Conflicting media chunk count");
            return true;
        }
        return false;
    }

    private static void requireIdentity(Snapshot snapshot, Map<String, Object> row) {
        if (((Number) row.get("user_id")).longValue() != snapshot.userId() || !snapshot.filename().equals(row.get("filename")))
            throw new IllegalArgumentException("Legacy ownership or initialization mismatch");
    }

    private static void requireLive(Snapshot snapshot) {
        long remaining = snapshot.expiresAt() - System.currentTimeMillis();
        if (remaining <= 0 || remaining > 86_400_000L) throw new IllegalArgumentException("Legacy metadata expired or has invalid TTL");
    }

    private String encode(UploadLedger ledger) {
        try { return json.writeValueAsString(ledger); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("Cannot encode imported ledger", failure); }
    }

    private static final class DigestSink extends OutputStream {
        private final MessageDigest digest;
        private long length;
        DigestSink() throws java.security.NoSuchAlgorithmException { digest = MessageDigest.getInstance("SHA-256"); }
        @Override public void write(int value) throws IOException { write(new byte[]{(byte) value}, 0, 1); }
        @Override public void write(byte[] bytes, int offset, int size) throws IOException {
            if (size > 5L * 1024 * 1024 - length) throw new IOException("Legacy part exceeds 5 MiB");
            digest.update(bytes, offset, size);
            length += size;
        }
    }
}
