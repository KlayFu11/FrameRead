package com.example.server.service;

import com.example.server.common.ErrorCode;
import com.example.server.config.UrlImportProperties;
import com.example.server.entity.MediaFile;
import com.example.server.exception.BusinessException;
import com.example.server.mapper.MediaFileMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

import static com.example.server.config.DatabaseClockConfig.DEFAULT_CLOCK;

@Service
public class UrlImportStore {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;
    private final MediaFileMapper media;
    private final UrlImportProperties properties;
    private final Clock clock;
    private final String instance = UUID.randomUUID().toString();

    public UrlImportStore(JdbcTemplate jdbc, PlatformTransactionManager manager, ObjectMapper json,
                          MediaFileMapper media, UrlImportProperties properties) {
        this(jdbc, manager, json, media, properties, DEFAULT_CLOCK);
    }

    @Autowired
    public UrlImportStore(JdbcTemplate jdbc, PlatformTransactionManager manager, ObjectMapper json,
                          MediaFileMapper media, UrlImportProperties properties, Clock clock) {
        this.clock = clock;
        this.jdbc = jdbc; this.json = json; this.media = media; this.properties = properties;
        properties.validate();
        transactions = new TransactionTemplate(manager);
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transactions.setTimeout(Math.toIntExact((properties.getPublicationMs() + 999) / 1000));
    }

    public Preparation begin(Long userId) {
        if (userId == null || userId <= 0) throw new IllegalArgumentException("Missing authenticated user");
        String id = UUID.randomUUID().toString();
        long deadline = System.currentTimeMillis() + properties.getTotalMs();
        Ledger ledger = new Ledger();
        ProcessHandle owner = ProcessHandle.current();
        ledger.ownerPid = owner.pid();
        ledger.ownerStarted = owner.info().startInstant().orElseThrow().toEpochMilli();
        ProcessIdentity.forPid(owner.pid()).ifPresent(identity -> {
            ledger.ownerBootId = identity.bootId();
            ledger.ownerStartTicks = identity.startTicks();
        });
        for (int slot = 0; slot < properties.getHostSlots(); slot++) {
            try {
                jdbc.update("INSERT INTO url_import_preparations(id,user_id,host_id,owner_instance,active_user_id," +
                                "active_host_slot,deadline,next_scan_at,ledger) VALUES(?,?,?,?,?,?,?,?,?)",
                        id, userId, properties.getHostId(), instance, userId, slot, deadline, deadline, encode(ledger));
                return read(id);
            } catch (DuplicateKeyException occupied) {
                // 两个唯一约束分别裁决同用户和同物理宿主的名额，不先查数量。
                if (slot + 1 == properties.getHostSlots())
                    throw new BusinessException(ErrorCode.RATE_LIMITED, "当前导入名额已占用，请等待已有导入结束");
            }
        }
        throw new IllegalStateException("No configured source slot");
    }

    public Preparation read(String id) {
        validateId(id);
        List<Preparation> rows = jdbc.query("SELECT * FROM url_import_preparations WHERE id=? AND deleted=0", this::map, id);
        if (rows.isEmpty()) throw new IllegalStateException("Import preparation is missing");
        return rows.getFirst();
    }

    <T> T locked(String id, Function<Preparation, T> action) {
        return locked(id, action, transactions, Long.MAX_VALUE);
    }

    private <T> T locked(String id, Function<Preparation, T> action, TransactionTemplate transaction, long deadline) {
        validateId(id);
        return transaction.execute(status -> {
            if (deadline != Long.MAX_VALUE) TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void beforeCommit(boolean readOnly) { requireWithinDeadline(deadline); }
            });
            List<Preparation> rows = jdbc.query("SELECT * FROM url_import_preparations WHERE id=? AND deleted=0 FOR UPDATE", this::map, id);
            if (rows.isEmpty()) throw new IllegalStateException("Import preparation is missing");
            Preparation row = rows.getFirst();
            T value = action.apply(row);
            requireWithinDeadline(deadline);
            schedule(row);
            boolean released = row.ledger.treeStopped && !"WRITING".equals(row.ledger.objectState) &&
                    !"UNKNOWN".equals(row.ledger.objectState) && !"PREPARING".equals(row.state);
            if (jdbc.update("UPDATE url_import_preparations SET state=?,media_id=?,cleanup_status=?,next_scan_at=?," +
                            "ledger=?,active_user_id=?,active_host_slot=?,version=version+1,updated_at=CURRENT_TIMESTAMP(3) " +
                            "WHERE id=? AND version=? AND deleted=0", row.state, row.mediaId, row.cleanupStatus, row.nextScanAt,
                    encode(row.ledger), released ? null : row.userId, released ? null : row.slot, id, row.version) != 1)
                throw new IllegalStateException("Import preparation version changed");
            return value;
        });
    }

    public void fetchStopped(String id) { locked(id, row -> { row.ledger.treeStopped = true; return null; }); }

    public void fetchStarted(String id) {
        locked(id, row -> { requirePreparing(row); row.ledger.treeStopped = false; return null; });
    }

    public void objectStarted(String id) {
        locked(id, row -> {
            requirePreparing(row);
            if (!"NONE".equals(row.ledger.objectState)) throw new IllegalStateException("Object write already started");
            row.ledger.objectState = "WRITING";
            return null;
        });
    }

    public void objectSettled(String id) {
        locked(id, row -> {
            if (!"ADOPTED".equals(row.ledger.objectState)) row.ledger.objectState = "SETTLED";
            return null;
        });
    }

    public void objectUnknown(String id) {
        locked(id, row -> {
            if ("WRITING".equals(row.ledger.objectState)) row.ledger.objectState = "UNKNOWN";
            return null;
        });
    }

    public void close(String id) {
        locked(id, row -> { if ("PREPARING".equals(row.state)) row.state = "CLOSED"; return null; });
    }

    public MediaFile publish(String id, MediaFile candidate) {
        // 预读只缩短事务预算，资格和最终绑定仍在同一个行锁内裁决。
        long deadline = Math.min(read(id).deadline, System.currentTimeMillis() + properties.getPublicationMs());
        long remainingSeconds = (deadline - System.currentTimeMillis()) / 1000;
        if (remainingSeconds < 1) throw new IllegalStateException("Import publication budget has ended");
        TransactionTemplate publication = new TransactionTemplate(transactions.getTransactionManager());
        publication.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        publication.setTimeout(Math.toIntExact(remainingSeconds));
        return locked(id, row -> {
            requirePreparing(row);
            if (row.mediaId != null || candidate.getId() != null || !row.ledger.treeStopped ||
                    !"SETTLED".equals(row.ledger.objectState)) throw new IllegalStateException("Import cannot be published");
            candidate.setUserId(row.userId);
            candidate.setStatus("COMPLETED");
            candidate.setUploadTime(LocalDateTime.now(clock));
            if (candidate.getSourceType() == null || candidate.getSourceIdentity() == null ||
                    candidate.getSourceSha256() == null || !candidate.getSourceSha256().matches("[0-9a-f]{64}"))
                throw new IllegalStateException("Source identity or actual byte digest is missing");
            if (media.insert(candidate) != 1) throw new IllegalStateException("Imported media was not saved");
            row.mediaId = candidate.getId();
            row.state = "PUBLISHED";
            row.ledger.objectState = "ADOPTED";
            row.ledger.objectDone = true;
            return candidate;
        }, publication, deadline);
    }

    public List<String> due() {
        return jdbc.queryForList("SELECT id FROM url_import_preparations WHERE deleted=0 AND next_scan_at<=? " +
                "ORDER BY next_scan_at,id LIMIT ?", String.class, System.currentTimeMillis(), properties.getScanBatch());
    }

    public String instance() { return instance; }

    public int retryExhausted(String id) {
        return locked(id, row -> {
            if ("PREPARING".equals(row.state)) throw new IllegalStateException("Active import cannot be retried as cleanup");
            if (row.ledger.claim != null && row.ledger.claimUntil > System.currentTimeMillis()) return 0;
            int reset = 0;
            if (!row.ledger.localDone && row.ledger.localAttempts >= properties.getMaxAttempts()) {
                row.ledger.localAttempts = 0; row.ledger.localNext = 0; reset++;
            }
            if (!row.ledger.objectDone && !"ADOPTED".equals(row.ledger.objectState) &&
                    row.ledger.objectAttempts >= properties.getMaxAttempts()) {
                row.ledger.objectAttempts = 0; row.ledger.objectNext = 0; reset++;
            }
            return reset;
        });
    }

    public Path directory(Preparation row) {
        validateId(row.id); validateId(row.ownerInstance);
        Path base = Path.of(properties.getDirectory()).toAbsolutePath().normalize();
        Path target = base.resolve(row.ownerInstance).resolve(row.id).normalize();
        if (!target.startsWith(base)) throw new IllegalStateException("Import path escaped configured directory");
        return target;
    }

    private void schedule(Preparation row) {
        long now = System.currentTimeMillis();
        if ("PREPARING".equals(row.state)) {
            row.cleanupStatus = "ACTIVE"; row.nextScanAt = row.deadline; return;
        }
        Ledger ledger = row.ledger;
        if ("NONE".equals(ledger.objectState) || "ADOPTED".equals(ledger.objectState)) ledger.objectDone = true;
        boolean localPending = !ledger.localDone && ledger.localAttempts < properties.getMaxAttempts();
        boolean objectPending = !ledger.objectDone && ledger.objectAttempts < properties.getMaxAttempts();
        row.cleanupStatus = localPending || objectPending ? "PENDING" :
                (ledger.localDone && ledger.objectDone ? "DONE" : "EXHAUSTED");
        row.nextScanAt = null;
        if (localPending) row.nextScanAt = Math.max(now, ledger.localNext);
        if (objectPending) row.nextScanAt = row.nextScanAt == null ? Math.max(now, ledger.objectNext) :
                Math.min(row.nextScanAt, Math.max(now, ledger.objectNext));
        if (row.nextScanAt != null && ledger.claim != null) row.nextScanAt = Math.max(row.nextScanAt, ledger.claimUntil);
    }

    private Preparation map(ResultSet rs, int index) throws SQLException {
        Preparation row = new Preparation();
        row.id = rs.getString("id"); row.userId = rs.getLong("user_id");
        row.hostId = rs.getString("host_id"); row.ownerInstance = rs.getString("owner_instance");
        row.slot = (Integer) rs.getObject("active_host_slot"); row.deadline = rs.getLong("deadline");
        row.state = rs.getString("state"); row.mediaId = (Long) rs.getObject("media_id");
        row.version = rs.getLong("version"); row.cleanupStatus = rs.getString("cleanup_status");
        row.objectKey = "url-imports/" + row.id + "/original";
        try { row.ledger = json.readValue(rs.getString("ledger"), Ledger.class); }
        catch (JsonProcessingException error) { throw new IllegalStateException("Import ledger cannot be read", error); }
        return row;
    }

    private String encode(Ledger value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException error) { throw new IllegalStateException("Import ledger cannot be saved", error); }
    }

    private static void requirePreparing(Preparation row) {
        if (!"PREPARING".equals(row.state) || row.deadline <= System.currentTimeMillis())
            throw new IllegalStateException("Import publication eligibility has ended");
    }

    private static void requireWithinDeadline(long deadline) {
        if (System.currentTimeMillis() >= deadline) throw new IllegalStateException("Import publication budget has ended");
    }

    public static void validateId(String id) {
        if (id == null || !UUID.fromString(id).toString().equals(id)) throw new IllegalArgumentException("Invalid import preparation id");
    }

    public static class Preparation {
        public String id, hostId, ownerInstance, state, objectKey, cleanupStatus;
        public Long userId, mediaId, nextScanAt;
        public Integer slot;
        public long deadline, version;
        public Ledger ledger;
    }

    public static class Ledger {
        public String objectState = "NONE";
        public boolean treeStopped = true;
        public boolean localDone, objectDone;
        public int localAttempts, objectAttempts;
        public long localNext, objectNext, claimUntil;
        public long ownerPid, ownerStarted;
        public long ownerStartTicks;
        public String ownerBootId;
        public String claim, localReason, objectReason;
    }
}
