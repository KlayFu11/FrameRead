import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

class VerifyMigrations {
    public static void main(String[] args) {
        try { run(args); }
        catch (Exception failure) {
            // JDBC/Flyway 异常可能带连接配置，只保留安全失败分类和非零退出。
            System.err.println("Migration verification failed; inspect the dedicated fixture schemas");
            System.exit(1);
        }
    }

    private static void run(String[] args) throws Exception {
        if (args.length != 1 || !"FrameRead-S12".equals(System.getenv("WSL_DISTRO_NAME"))
                || !Path.of("").toRealPath().equals(Path.of("/root/frameread-s12"))) throw new IllegalArgumentException();
        String user = System.getenv("DB_USERNAME");
        String password = System.getenv("DB_PASSWORD");
        if (user == null || !user.matches("[a-zA-Z0-9_]{1,32}") || password == null) throw new IllegalArgumentException();
        Path output = Path.of(args[0]).toAbsolutePath().normalize();
        if (!output.startsWith(Path.of("/root/frameread-s12/runtime/s12"))) throw new IllegalArgumentException();
        Files.createDirectory(output);
        var evidence = new LinkedHashMap<String, Object>();
        evidence.put("passed", false);
        evidence.put("scope", "isolated real MySQL fixture schemas; no application database writes");
        String run = UUID.randomUUID().toString().replace("-", "");
        String empty = "s12_empty_" + run;
        String legacy = "s12_legacy_" + run;
        evidence.put("schemasRetained", List.of(empty, legacy));
        try {
            for (String schema : List.of(empty, legacy)) {
                String statement = "CREATE DATABASE `" + schema + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci; "
                        + "GRANT ALL ON `" + schema + "`.* TO '" + user + "'@'%';";
                Process process = new ProcessBuilder("docker", "--host", "unix:///var/run/docker.sock", "compose",
                        "--project-name", "frameread-s12", "--env-file", ".env", "exec", "-T", "mysql", "sh", "-c",
                        "MYSQL_PWD=\"$MYSQL_ROOT_PASSWORD\" mysql -uroot -e \"$1\"", "sh", statement)
                        .redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
                if (!process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    throw new IllegalStateException();
                }
                if (process.exitValue() != 0) throw new IllegalStateException();
            }
            String emptyUrl = url(empty);
            Flyway blank = flyway(emptyUrl, user, password, null);
            int applied = blank.migrate().migrationsExecuted;
            blank.validate();
            require(applied == 13 && blank.migrate().migrationsExecuted == 0);
            evidence.put("empty", Map.of("migrationsApplied", applied, "validationPassed", true, "secondRunApplied", 0));

            String legacyUrl = url(legacy);
            require(flyway(legacyUrl, user, password, "6").migrate().migrationsExecuted == 6);
            String checkpoint = "{\"claimed\":true,\"attempts\":3,\"leaseUntil\":1700000000000,\"recoverUntil\":1700000010000}";
            try (Connection connection = DriverManager.getConnection(legacyUrl, user, password)) {
                try (var statement = connection.createStatement()) {
                    statement.executeUpdate("INSERT INTO users(id,username,password,nickname) VALUES(1,'s12_migration_fixture','non-login-fixture','fixture')");
                    statement.executeUpdate("INSERT INTO media_files(id,user_id,filename,status,file_path,ai_summary,transcript_text) "
                            + "VALUES(1,1,'legacy.mp4','COMPLETED','migration-fixture/not-a-real-object','legacy summary','legacy transcript')");
                    statement.executeUpdate("INSERT INTO failed_analysis_tasks(media_id,action,content_hash,user_goal,attempt_count,error_type) "
                            + "VALUES(1,'START_ANALYSIS','fixture','legacy goal',1,'FIXTURE')");
                }
                try (var statement = connection.prepareStatement("INSERT INTO agent_checkpoints(media_id,checkpoint_key,stage,payload) VALUES(1,'work:v2:fixture','EXECUTING',?)")) {
                    statement.setString(1, checkpoint);
                    statement.executeUpdate();
                }
            }
            Flyway upgrade = flyway(legacyUrl, user, password, null);
            int upgraded = upgrade.migrate().migrationsExecuted;
            upgrade.validate();
            require(upgraded == 7 && upgrade.migrate().migrationsExecuted == 0);
            try (Connection connection = DriverManager.getConnection(legacyUrl, user, password)) {
                try (var statement = connection.createStatement(); var row = statement.executeQuery(
                        "SELECT filename,ai_summary,transcript_text,deleted,fixed_materials_fingerprint,analysis_summary_sequence FROM media_files WHERE id=1")) {
                    require(row.next() && "legacy.mp4".equals(row.getString(1)) && "legacy summary".equals(row.getString(2))
                            && "legacy transcript".equals(row.getString(3)) && row.getInt(4) == 0 && row.getString(5) == null && row.getLong(6) == 0);
                }
                try (var statement = connection.createStatement(); var row = statement.executeQuery(
                        "SELECT payload,CAST(UNIX_TIMESTAMP(due_at)*1000 AS SIGNED) FROM agent_checkpoints WHERE media_id=1")) {
                    require(row.next() && checkpoint.equals(row.getString(1)) && row.getLong(2) == 1700000000000L);
                }
                try (var statement = connection.createStatement(); var row = statement.executeQuery(
                        "SELECT notify_status,notified_at IS NOT NULL FROM failed_analysis_tasks WHERE media_id=1")) {
                    require(row.next() && "SENT".equals(row.getString(1)) && row.getBoolean(2));
                }
            }
            evidence.put("nonEmptyV6", Map.of("upgradeMigrations", upgraded, "legacyMediaPreserved", true,
                    "checkpointPayloadPreserved", true, "claimedWorkDueBackfilled", true, "oldFailureNotRenotified", true,
                    "validationPassed", true, "secondRunApplied", 0));
            evidence.put("limitations", List.of("controlled V6 records only; not every historical schema or business payload",
                    "fixture objects are not real media; no application recovery or model execution tested"));
            evidence.put("passed", true);
        } finally {
            Files.writeString(output.resolve("migration-evidence.json"), new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(evidence));
        }
        System.out.println("Empty and non-empty migration assertions passed; fixture schemas retained");
    }

    private static String url(String schema) {
        return "jdbc:mysql://127.0.0.1:13307/" + schema + "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC";
    }

    private static Flyway flyway(String url, String user, String password, String target) {
        var configuration = Flyway.configure().dataSource(url, user, password).locations("classpath:db/migration").cleanDisabled(true);
        if (target != null) configuration.target(target);
        return configuration.load();
    }

    private static void require(boolean condition) { if (!condition) throw new IllegalStateException("Migration assertion failed"); }
}
