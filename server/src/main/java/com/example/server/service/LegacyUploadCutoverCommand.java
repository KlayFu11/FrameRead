package com.example.server.service;

import com.example.server.config.UploadStorageConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

/** 本地显式入口，不启动 Spring Boot、HTTP、MQ、调度器或模型。 */
public final class LegacyUploadCutoverCommand {
    private static final String PREFIX = "upload:chunked:";
    private LegacyUploadCutoverCommand() { }

    public static void main(String[] args) throws Exception {
        boolean apply = args.length == 2 && "--apply".equals(args[0]) && "--old-writers-drained".equals(args[1]);
        if (!apply && !(args.length == 1 && "--inventory".equals(args[0])))
            throw new IllegalArgumentException("Usage: --inventory | --apply --old-writers-drained");
        var source = new DriverManagerDataSource(required("DB_URL"), required("DB_USERNAME"), required("DB_PASSWORD"));
        var configuration = new RedisStandaloneConfiguration(env("REDIS_HOST", "localhost"), Integer.parseInt(env("REDIS_PORT", "6379")));
        configuration.setDatabase(Integer.parseInt(env("REDIS_DATABASE", "0")));
        String password = System.getenv("REDIS_PASSWORD");
        if (password != null && !password.isBlank()) configuration.setPassword(password);
        LettuceConnectionFactory factory = new LettuceConnectionFactory(configuration);
        factory.afterPropertiesSet();
        factory.start();
        UploadObjectStore objects = null;
        int rejected = 0;
        ObjectMapper json = new ObjectMapper();
        try {
            StringRedisTemplate redis = new StringRedisTemplate(factory);
            Set<String> keys = new TreeSet<>();
            try (Cursor<String> cursor = redis.scan(ScanOptions.scanOptions().match(PREFIX + "*").count(200).build())) {
                while (cursor.hasNext()) {
                    keys.add(cursor.next());
                    if (keys.size() > 10_000) throw new IllegalStateException("Inventory exceeds local cutover limit");
                }
            }
            Set<String> ids = new TreeSet<>();
            for (String key : keys) {
                String suffix = key.substring(PREFIX.length());
                String id = suffix.split(":", 2)[0];
                try {
                    UploadSessionStore.validateId(id);
                    if (!suffix.equals(id) && !suffix.equals(id + ":parts") && !suffix.equals(id + ":completed"))
                        throw new IllegalArgumentException("Unknown suffix");
                    ids.add(id);
                } catch (IllegalArgumentException invalid) { rejected++; }
            }
            List<LegacyUploadCutover.Snapshot> snapshots = new ArrayList<>();
            Map<Long, Integer> receipts = new HashMap<>();
            for (String id : ids) {
                try {
                    Map<Object, Object> metadata = redis.opsForHash().entries(PREFIX + id);
                    if (metadata.isEmpty()) throw new IllegalArgumentException("Metadata missing");
                    String receipt = redis.opsForValue().get(PREFIX + id + ":completed");
                    Long mediaId = receipt == null ? null : Long.valueOf(receipt);
                    Set<String> rawParts = redis.opsForSet().members(PREFIX + id + ":parts");
                    Set<Integer> parts = new TreeSet<>();
                    if (rawParts != null) for (String raw : rawParts) {
                        int index = Integer.parseInt(raw);
                        if (!Integer.toString(index).equals(raw)) throw new IllegalArgumentException("Invalid part encoding");
                        parts.add(index);
                    }
                    Long ttl = redis.getExpire(PREFIX + id, TimeUnit.MILLISECONDS);
                    if (ttl == null || ttl <= 0 || ttl > 86_400_000L) throw new IllegalArgumentException("Invalid metadata TTL");
                    var snapshot = new LegacyUploadCutover.Snapshot(id, Long.parseLong((String) metadata.get("userId")),
                            (String) metadata.get("filename"), Integer.parseInt((String) metadata.get("totalChunks")),
                            mediaId, parts, System.currentTimeMillis() + ttl);
                    snapshots.add(snapshot);
                    if (mediaId != null) receipts.merge(mediaId, 1, Integer::sum);
                } catch (RuntimeException invalid) {
                    rejected++;
                    System.out.println(json.writeValueAsString(Map.of("uploadId", id, "result", "UNTRUSTED_METADATA", "errorType", invalid.getClass().getSimpleName())));
                }
            }
            // 不让一条无法解析的旧回执绕过全量唯一性核对。
            if (apply && rejected != 0) {
                System.out.println(json.writeValueAsString(Map.of("at", Instant.now().toString(), "mode", "apply",
                        "legacyKeys", keys.size(), "metadataSnapshots", snapshots.size(), "rejected", rejected, "redisModified", false)));
                throw new IllegalStateException("Untrusted inventory prevents apply; no database changes made");
            }
            if (apply && snapshots.stream().anyMatch(snapshot -> snapshot.mediaId() == null)) {
                String endpoint = required("MINIO_ENDPOINT");
                var storage = new UploadStorageConfig();
                var client = storage.uploadChunkMinioClient(endpoint, required("MINIO_ACCESS_KEY"), required("MINIO_SECRET_KEY"), 120_000);
                objects = new UploadObjectStore(client, client, env("MINIO_BUCKET", "media"), endpoint, 120_000, 600_000);
            }
            var cutover = new LegacyUploadCutover(new JdbcTemplate(source), new DataSourceTransactionManager(source), json, objects);
            for (var snapshot : snapshots) {
                try {
                    String result;
                    if (snapshot.mediaId() != null) {
                        if (receipts.get(snapshot.mediaId()) != 1) throw new IllegalArgumentException("Multiple legacy receipts for media");
                        result = cutover.completed(snapshot, apply);
                    } else result = apply ? cutover.unfinished(snapshot, true) : "UNFINISHED_OBJECTS_NOT_VERIFIED";
                    System.out.println(json.writeValueAsString(Map.of("uploadId", snapshot.uploadId(), "result", result, "parts", snapshot.parts().size())));
                } catch (Exception failure) {
                    rejected++;
                    System.out.println(json.writeValueAsString(Map.of("uploadId", snapshot.uploadId(), "result", "REJECTED", "errorType", failure.getClass().getSimpleName())));
                }
            }
            System.out.println(json.writeValueAsString(Map.of("at", Instant.now().toString(), "mode", apply ? "apply" : "inventory",
                    "legacyKeys", keys.size(), "metadataSnapshots", snapshots.size(), "rejected", rejected, "redisModified", false)));
        } finally {
            if (objects != null) objects.close();
            factory.destroy();
        }
        if (rejected != 0) throw new IllegalStateException("Cutover has rejected entries; preserve legacy resources and inspect inventory");
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + name);
        return value;
    }
    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
