package com.example.server.service;

import com.example.server.common.ErrorCode;
import com.example.server.config.UploadProperties;
import com.example.server.entity.MediaFile;
import com.example.server.exception.BusinessException;
import com.example.server.mapper.MediaFileMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

import static com.example.server.config.DatabaseClockConfig.DEFAULT_CLOCK;

@Service
public class UploadSessionStore {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;
    private final MediaFileMapper media;
    private final UploadProperties properties;
    private final Clock clock;

    public UploadSessionStore(JdbcTemplate jdbc, PlatformTransactionManager manager, ObjectMapper json,
                              MediaFileMapper media, UploadProperties properties) {
        this(jdbc, manager, json, media, properties, DEFAULT_CLOCK);
    }

    @Autowired
    public UploadSessionStore(JdbcTemplate jdbc, PlatformTransactionManager manager, ObjectMapper json,
                              MediaFileMapper media, UploadProperties properties, Clock clock) {
        this.clock = clock;
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(manager);
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.json = json;
        this.media = media;
        this.properties = properties;
        properties.validate();
    }

    public String initialize(String filename, int totalChunks, Long userId) {
        String id = UUID.randomUUID().toString();
        long expires = now() + properties.getIdleMs();
        jdbc.update("INSERT INTO upload_sessions(upload_id,user_id,filename,total_chunks,state,expires_at,next_scan_at,ledger) " +
                        "VALUES(?,?,?,?,'RECEIVING',?,?,?)", id, userId, filename, totalChunks, expires, expires, encode(new UploadLedger()));
        return id;
    }

    public Session read(String id, Long userId) {
        validateId(id);
        List<Session> rows = jdbc.query("SELECT * FROM upload_sessions WHERE upload_id=? AND deleted=0", this::map, id);
        if (rows.isEmpty()) throw unavailable();
        return owned(rows.getFirst(), userId);
    }

    public <T> T locked(String id, Long userId, Function<Session, T> action) {
        validateId(id);
        return transactions.execute(status -> {
            List<Session> rows = jdbc.query("SELECT * FROM upload_sessions WHERE upload_id=? AND deleted=0 FOR UPDATE", this::map, id);
            if (rows.isEmpty()) throw unavailable();
            Session session = owned(rows.getFirst(), userId);
            T result = action.apply(session);
            schedule(session);
            int saved = jdbc.update("UPDATE upload_sessions SET state=?,expires_at=?,next_scan_at=?,cleanup_status=?,ledger=?," +
                            "updated_at=CURRENT_TIMESTAMP(3),version=version+1 WHERE upload_id=? AND version=? AND deleted=0",
                    session.state, session.expiresAt, session.nextScanAt, session.cleanupStatus, encode(session.ledger), id, session.version);
            if (saved != 1) throw new IllegalStateException("上传会话版本发生冲突");
            return result;
        });
    }

    public MediaFile binding(String id) {
        validateId(id);
        return media.selectByUploadId(id);
    }

    public MediaFile insertMedia(Session session, String url, String hash, String sourceSha256) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("Upload publication requires a transaction");
        MediaFile row = new MediaFile();
        row.setUserId(session.userId);
        row.setFilename(session.filename);
        row.setFilePath(url);
        row.setContentHash(hash);
        row.setSourceType("LOCAL");
        row.setSourceSha256(sourceSha256);
        row.setStatus("COMPLETED");
        row.setUploadTime(LocalDateTime.now(clock));
        row.setUploadId(session.id);
        row.setUploadTotalChunks(session.totalChunks);
        if (media.insert(row) != 1) throw new IllegalStateException("上传媒体未保存");
        return row;
    }

    public List<String> due() {
        return jdbc.queryForList("SELECT upload_id FROM upload_sessions WHERE deleted=0 AND next_scan_at<=? " +
                        "ORDER BY next_scan_at,upload_id LIMIT ?", String.class, now(), properties.getScanBatch());
    }

    public int retryExhausted(String id) {
        return locked(id, null, session -> {
            int reset = 0;
            long now = now();
            for (UploadLedger.Operation operation : session.ledger.getOperations().values()) {
                if (!operation.isAdopted() && !operation.isCleanupDone() && operation.getAttempts() >= properties.getMaxAttempts() &&
                        (operation.getClaim() == null || operation.getClaimUntil() <= now)) {
                    operation.setAttempts(0); operation.setNextAttempt(now); operation.setClaim(null); operation.setClaimUntil(0); reset++;
                }
            }
            return reset;
        });
    }

    private Session owned(Session row, Long userId) {
        if (userId != null && !Objects.equals(row.userId, userId)) throw new SecurityException("无权访问该上传任务");
        return row;
    }

    private Session map(ResultSet row, int index) throws SQLException {
        Session session = new Session();
        session.id = row.getString("upload_id");
        session.userId = row.getLong("user_id");
        session.filename = row.getString("filename");
        session.totalChunks = row.getInt("total_chunks");
        session.state = row.getString("state");
        session.expiresAt = row.getLong("expires_at");
        session.version = row.getLong("version");
        session.cleanupStatus = row.getString("cleanup_status");
        try { session.ledger = json.readValue(row.getString("ledger"), UploadLedger.class); }
        catch (JsonProcessingException e) { throw new IllegalStateException("上传资源台账不可读取", e); }
        return session;
    }

    private String encode(UploadLedger ledger) {
        try { return json.writeValueAsString(ledger); }
        catch (JsonProcessingException e) { throw new IllegalStateException("上传资源台账不可保存", e); }
    }

    private void schedule(Session session) {
        long now = now();
        boolean live = "RECEIVING".equals(session.state) || "MERGING".equals(session.state);
        boolean inFlight = session.ledger.getOperations().values().stream().anyMatch(op -> op.eligible(now));
        Long next = "RECEIVING".equals(session.state) && (session.expiresAt > now || !inFlight) ? session.expiresAt : null;
        boolean pending = false;
        boolean exhausted = false;
        for (UploadLedger.Operation operation : session.ledger.getOperations().values()) {
            if (operation.isAdopted() || operation.isCleanupDone()) continue;
            if (operation.eligible(now)) next = earlier(next, Math.min(operation.getLeaseUntil(), operation.getDeadline()));
            if (UploadState.referenced(session, operation) && live) continue;
            if (operation.getAttempts() >= properties.getMaxAttempts()) { exhausted = true; continue; }
            pending = true;
            long due = operation.eligible(now) ? Math.min(operation.getLeaseUntil(), operation.getDeadline()) : operation.getNextAttempt();
            if (operation.getClaim() != null) due = Math.max(due, operation.getClaimUntil());
            next = earlier(next, Math.max(now, due));
        }
        session.nextScanAt = next;
        session.cleanupStatus = pending ? "PENDING" : exhausted ? "EXHAUSTED" :
                (live ? "ACTIVE" : "DONE");
    }

    private Long earlier(Long left, long right) { return left == null ? right : Math.min(left, right); }
    public static long now() { return System.currentTimeMillis(); }
    public static BusinessException unavailable() { return new BusinessException(ErrorCode.UPLOAD_SESSION_UNAVAILABLE, "上传会话不存在或已关闭"); }
    public static BusinessException busy() { return new BusinessException(ErrorCode.UPLOAD_BUSY, "上传正在处理中，请稍后重试"); }
    public static void validateId(String id) {
        if (id == null) throw new IllegalArgumentException("invalid uploadId");
        try { if (!UUID.fromString(id).toString().equalsIgnoreCase(id)) throw new IllegalArgumentException(); }
        catch (IllegalArgumentException e) { throw new IllegalArgumentException("invalid uploadId"); }
    }

    public static class Session {
        public String id;
        public Long userId;
        public String filename;
        public int totalChunks;
        public String state;
        public long expiresAt;
        public long version;
        public Long nextScanAt;
        public String cleanupStatus;
        public UploadLedger ledger;
    }
}
