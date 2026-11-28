import com.example.server.dto.FixedMediaMaterials;
import com.example.server.service.FixedMaterialFingerprint;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

class InspectMaterials {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SCOPE = "READ_ONLY_FIXED_MATERIAL_SNAPSHOT";
    private static final int MAXIMUM_PAYLOAD_BYTES = 96 * 1024 * 1024;

    public static void main(String[] args) {
        try {
            System.exit(run(args));
        } catch (Exception failure) {
            // SDK、JSON 和 JDBC 异常可能包含对象内容、连接信息或本地配置，禁止打印异常链。
            System.err.println("{\"ok\":false,\"scope\":\"" + SCOPE + "\",\"reason\":\"INSPECTION_SETUP_FAILED\"}");
            System.exit(1);
        }
    }

    private static int run(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("--self-test")) {
            var cue = new FixedMediaMaterials.TextObservation(1200, 3360, "first spoken phrase", "first spoken phrase", "CUE", "VALID");
            var text = new FixedMediaMaterials.TextMaterial("SUBTITLE", "en", "MANUAL", "CUE", "json", new byte[0], List.of(cue), List.of());
            require(consumesSubtitle("[00:01] PLATFORM_SUBTITLE: first spoken phrase", text), "POSITIVE_REPORT_REJECTED");
            require(consumesSubtitle("> first spoken phrase\n> [00:01] (1200–3360 ms, PLATFORM_SUBTITLE)", text), "POSITIVE_ANSWER_REJECTED");
            for (String invalid : List.of("[00:10] PLATFORM_SUBTITLE: first spoken phrase",
                    "[00:01] PLATFORM_SUBTITLE: another unrelated phrase", "[00:01] first spoken phrase",
                    "PLATFORM_SUBTITLE: first spoken phrase")) {
                require(!consumesSubtitle(invalid, text), "INVALID_CONSUMER_ACCEPTED");
            }
            var preciseCue = new FixedMediaMaterials.TextObservation(5318, 7974, "first spoken phrase", "first spoken phrase", "CUE", "VALID");
            var preciseText = new FixedMediaMaterials.TextMaterial("SUBTITLE", "en", "MANUAL", "CUE", "json", new byte[0], List.of(preciseCue), List.of());
            require(consumesSubtitle("first spoken phrase [00:05.318–00:07.974] PLATFORM_SUBTITLE", preciseText), "MILLISECOND_RANGE_REJECTED");
            require(consumesSubtitle("first spoken phrase [00:05.318] PLATFORM_SUBTITLE", preciseText), "MILLISECOND_POINT_REJECTED");
            for (String invalid : List.of("another unrelated phrase [00:05.318–00:07.974] PLATFORM_SUBTITLE",
                    "first spoken phrase [00:15.318–00:17.974] PLATFORM_SUBTITLE",
                    "first spoken phrase [00:05.318–00:17.974] PLATFORM_SUBTITLE",
                    "first spoken phrase [00:07.974–00:05.318] PLATFORM_SUBTITLE",
                    "first spoken phrase [00:05.318–00:07.974] ASR")) {
                require(!consumesSubtitle(invalid, preciseText), "INVALID_PRECISE_CONSUMER_ACCEPTED");
            }
            String chinesePhrase = "有没有办法让我们创造的数字体验真正丰富我们的物质生活";
            var chineseCue = new FixedMediaMaterials.TextObservation(0, 6500, chinesePhrase, chinesePhrase, "CUE", "VALID");
            var chineseText = new FixedMediaMaterials.TextMaterial("SUBTITLE", "zh", "AUTOMATIC", "CUE", "json", new byte[0], List.of(chineseCue), List.of());
            String separatedCitation = "“" + chinesePhrase + "”\n\n- **时间**：[00:00–00:06]\n- **来源**：`PLATFORM_SUBTITLE`";
            require(consumesSubtitle(separatedCitation, chineseText), "ADJACENT_CITATION_REJECTED");
            for (String invalid : List.of(separatedCitation.replace(chinesePhrase, "完全不相关而且不是原字幕的另一句话"),
                    separatedCitation.replace("00:00–00:06", "00:10–00:16"),
                    separatedCitation.replace("PLATFORM_SUBTITLE", "ASR"),
                    separatedCitation.replace("PLATFORM_SUBTITLE", "NOT_PLATFORM_SUBTITLE"),
                    separatedCitation.replace("\n\n- **时间**", "\n\n\n- **时间**"))) {
                require(!consumesSubtitle(invalid, chineseText), "INVALID_ADJACENT_CITATION_ACCEPTED");
            }
            System.out.println("{\"consumerAssertionSelfTest\":true,\"cases\":19,\"modelCalls\":0}");
            return 0;
        }
        Path reportFile = null;
        Path answerFile = null;
        if (args.length == 4 && args[0].equals("--consumers")) {
            reportFile = consumerFile(args[2]);
            answerFile = consumerFile(args[3]);
            args = new String[]{args[1]};
        }
        if (args.length < 1 || args.length > 8) {
            System.err.println("Usage: java -cp CLASSPATH scripts/acceptance/InspectMaterials.java MEDIA_ID [MEDIA_ID ...] (maximum 8)");
            return 2;
        }
        List<Long> ids = new ArrayList<>();
        for (String argument : args) {
            if (!argument.matches("[1-9][0-9]{0,18}")) throw new IllegalArgumentException();
            ids.add(Long.parseLong(argument));
        }
        String database = required("DB_URL");
        if (!"FrameRead-S12".equals(System.getenv("WSL_DISTRO_NAME"))
                || !Path.of("").toRealPath().equals(Path.of("/root/frameread-s12"))
                || !database.matches("jdbc:mysql://127\\.0\\.0\\.1:13307/media_db(?:\\?[^\\r\\n]*)?")
                || !"http://127.0.0.1:19000".equals(required("MINIO_ENDPOINT"))) {
            System.err.println("{\"ok\":false,\"scope\":\"" + SCOPE + "\",\"reason\":\"DEDICATED_S12_ENVIRONMENT_REQUIRED\"}");
            return 2;
        }
        String bucket = required("MINIO_BUCKET");
        var client = MinioClient.builder().endpoint("http://127.0.0.1:19000")
                .credentials(required("MINIO_ACCESS_KEY"), required("MINIO_SECRET_KEY"))
                .httpClient(new okhttp3.OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY)
                        .followRedirects(false).followSslRedirects(false)
                        .connectTimeout(Duration.ofSeconds(10)).readTimeout(Duration.ofSeconds(30))
                        .callTimeout(Duration.ofMinutes(2)).build()).build();
        DriverManager.setLoginTimeout(15);
        boolean allVerified = true;
        try (Connection connection = DriverManager.getConnection(database, required("DB_USERNAME"), required("DB_PASSWORD"))) {
            connection.setReadOnly(true);
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            connection.setAutoCommit(false);
            for (long id : ids) {
                var result = new LinkedHashMap<String, Object>();
                result.put("mediaId", id);
                result.put("scope", SCOPE);
                result.put("observedAt", Instant.now().toString());
                result.put("ok", false);
                String phase = "DATABASE_SNAPSHOT";
                try {
                    Row row = readRow(connection, id);
                    JsonNode manifest = JSON.readTree(row.manifest());
                    require(Objects.equals(row.fingerprint(), manifest.path("fingerprint").asText())
                            && Objects.equals(row.attemptId(), manifest.path("attemptId").asText()), "MANIFEST_IDENTITY_MISMATCH");
                    String object = manifest.path("objectName").asText();
                    require(object.startsWith("media/" + id + "/materials/" + row.attemptId() + "/")
                            && object.endsWith(".json") && !object.contains(".."), "MANIFEST_OBJECT_SCOPE_MISMATCH");
                    phase = "OBJECT_READ_AND_INTEGRITY";
                    byte[] payload;
                    try (var input = client.getObject(GetObjectArgs.builder().bucket(bucket).object(object).build())) {
                        payload = input.readNBytes(MAXIMUM_PAYLOAD_BYTES + 1);
                    }
                    require(payload.length <= MAXIMUM_PAYLOAD_BYTES, "PAYLOAD_TOO_LARGE");
                    String payloadSha = FixedMaterialFingerprint.sha256(payload);
                    require(payloadSha.equals(manifest.path("payloadSha256").asText()), "PAYLOAD_SHA256_MISMATCH");
                    FixedMediaMaterials material = JSON.readValue(payload, FixedMediaMaterials.class);
                    require(material.context() != null && row.fingerprint().equals(material.fingerprint())
                            && material.fingerprint().equals(FixedMaterialFingerprint.calculate(material)), "MATERIAL_FINGERPRINT_MISMATCH");
                    phase = "ADOPTION_CROSS_CHECK";
                    JsonNode adoption = JSON.readTree(row.adoption());
                    var text = material.text();
                    require(Objects.equals(value(adoption, "kind"), text == null ? "NONE" : text.kind())
                            && Objects.equals(value(adoption, "language"), text == null ? null : text.language())
                            && Objects.equals(value(adoption, "subtitleType"), text == null ? null : text.subtitleType())
                            && Objects.equals(value(adoption, "precision"), text == null ? null : text.precision()), "ADOPTION_FIELDS_MISMATCH");
                    result.put("schemaVersion", token(material.schemaVersion()));
                    result.put("fingerprint", material.fingerprint());
                    result.put("payloadSha256", payloadSha);
                    result.put("manifestAndPayloadVerified", true);
                    result.put("adoptionMatchesPayload", true);
                    result.put("text", textSummary(text));
                    if (reportFile != null) {
                        String report = JSON.readTree(Files.readAllBytes(reportFile)).path("data").path("result").asText();
                        String answer = JSON.readTree(Files.readAllBytes(answerFile)).path("data").asText();
                        result.put("reportUsesTimedSubtitle", consumesSubtitle(report, text));
                        result.put("followUpUsesTimedSubtitle", consumesSubtitle(answer, text));
                    }
                    List<Map<String, Object>> frames = new ArrayList<>();
                    for (var frame : material.frames()) {
                        require(frame != null, "NULL_FRAME");
                        var summary = new LinkedHashMap<String, Object>();
                        summary.put("timestampMs", frame.timestampMs());
                        summary.put("sha256", digest(frame.sha256()));
                        summary.put("ocrStatus", token(frame.ocrStatus()));
                        summary.put("objectStatus", token(frame.objectStatus()));
                        summary.put("precision", token(frame.precision()));
                        summary.put("ocrCharacters", frame.ocrText() == null ? 0 : frame.ocrText().length());
                        summary.put("ocrTextSha256", hashText(frame.ocrText()));
                        summary.put("ocrDiagnosticsPresent", frame.ocrText() != null
                                && Pattern.compile("(?m)^Estimating resolution as [0-9]+\\s*$").matcher(frame.ocrText()).find());
                        frames.add(summary);
                    }
                    result.put("frameCount", frames.size());
                    result.put("frames", frames);
                    result.put("frameSummarySha256", FixedMaterialFingerprint.sha256(JSON.writeValueAsBytes(frames)));
                    result.put("inputIdentity", identity(material.inputIdentity()));
                    if (row.sourceIdentity() != null) result.put("sourceIdentity", sourceIdentity(JSON.readTree(row.sourceIdentity())));
                    result.put("modelCallsByCategoryAndState", calls(connection, id));
                    // 这里只验证载荷完整性及实际保存的采用事实，不等同于报告质量、图片可读或本次模型成功。
                    result.put("limitations", List.of("snapshot integrity only; no report acceptance", "frame objects not fetched",
                            "model ledger counts cover all admissions; adopted ASR may have been reused",
                            "ASR provider/model are persisted descriptors, not independent upstream verification"));
                    result.put("ok", true);
                } catch (Exception failure) {
                    allVerified = false;
                    result.put("phase", phase);
                    result.put("reason", failure instanceof InspectionFailure expected ? expected.reason : "INSPECTION_FAILED");
                } finally {
                    connection.rollback();
                }
                System.out.println(JSON.writeValueAsString(result));
            }
        }
        return allVerified ? 0 : 1;
    }

    private static Row readRow(Connection connection, long id) throws Exception {
        try (var statement = connection.prepareStatement("SELECT m.deleted, m.fixed_materials_fingerprint, m.fixed_materials_attempt_id, "
                + "m.fixed_materials_adoption, m.source_identity, c.payload FROM media_files m "
                + "LEFT JOIN agent_checkpoints c ON c.media_id=m.id AND c.checkpoint_key='media:fixed-materials' WHERE m.id=?")) {
            statement.setLong(1, id);
            statement.setQueryTimeout(15);
            try (var row = statement.executeQuery()) {
                require(row.next(), "MEDIA_NOT_FOUND");
                require(row.getInt(1) == 0, "MEDIA_DELETED");
                String fingerprint = row.getString(2);
                String attempt = row.getString(3);
                require(fingerprint != null && fingerprint.matches("[0-9a-f]{64}") && attempt != null
                        && attempt.matches("[0-9a-fA-F-]{36}") && row.getString(4) != null && row.getString(6) != null, "FIXED_MATERIALS_NOT_AVAILABLE");
                return new Row(fingerprint, attempt, row.getString(4), row.getString(5), row.getString(6));
            }
        }
    }

    private static Path consumerFile(String value) throws Exception {
        Path file = Path.of(value).toRealPath();
        require(file.startsWith(Path.of("/root/frameread-s12/runtime/s12"))
                && Files.isRegularFile(file) && Files.size(file) <= 4 * 1024 * 1024, "INVALID_CONSUMER_FILE");
        return file;
    }

    private static boolean consumesSubtitle(String content, FixedMediaMaterials.TextMaterial text) {
        if (text == null || !"SUBTITLE".equals(text.kind()) || text.observations() == null) return false;
        String[] lines = content.split("\\R");
        String timestamp = "[0-9]+:[0-5][0-9](?::[0-5][0-9])?(?:\\.[0-9]{1,3})?";
        Pattern time = Pattern.compile("\\[(?<start>" + timestamp + ")(?:\\s*[–—-]\\s*(?<end>" + timestamp + "))?]");
        Pattern source = Pattern.compile("\\bPLATFORM_SUBTITLE\\b");
        for (int index = 0; index < lines.length; index++) {
            if (!source.matcher(lines[index]).find()) continue;
            // 引文、时间和来源可分行呈现，但只核对以来源行结束的最多四行，避免跨段任意拼接。
            String citation = String.join("\n", java.util.Arrays.copyOfRange(lines, Math.max(0, index - 3), index + 1));
            var match = time.matcher(citation);
            while (match.find()) {
                long millis = timestampMillis(match.group("start"));
                Long endMillis = match.group("end") == null ? null : timestampMillis(match.group("end"));
                if (endMillis != null && endMillis < millis) continue;
                long tolerance = match.group("start").contains(".") ? 0 : 1000;
                String window = normalize(citation);
                if (text.observations().stream().filter(Objects::nonNull).anyMatch(cue -> {
                    String phrase = normalize(cue.normalizedText());
                    return "VALID".equals(cue.status()) && phrase.length() >= 6 && window.contains(phrase)
                            && millis >= Math.max(0, cue.startMs() - tolerance) && millis <= cue.endMs()
                            && (endMillis == null || endMillis <= cue.endMs());
                })) return true;
            }
        }
        return false;
    }

    private static long timestampMillis(String value) {
        String[] parts = value.split("\\.", 2);
        long seconds = 0;
        for (String component : parts[0].split(":")) {
            seconds = Math.addExact(Math.multiplyExact(seconds, 60), Long.parseLong(component));
        }
        long fraction = parts.length == 1 ? 0 : Long.parseLong((parts[1] + "00").substring(0, 3));
        return Math.addExact(Math.multiplyExact(seconds, 1000), fraction);
    }

    private static String normalize(String value) {
        return value == null ? "" : value.toLowerCase(java.util.Locale.ROOT).replaceAll("[\\p{P}\\p{Z}\\s]+", "");
    }

    private static Map<String, Object> textSummary(FixedMediaMaterials.TextMaterial text) throws Exception {
        var result = new LinkedHashMap<String, Object>();
        if (text == null) {
            result.put("kind", "NONE");
            result.put("observationsCount", 0);
            return result;
        }
        result.put("kind", token(text.kind()));
        result.put("subtitleType", token(text.subtitleType()));
        result.put("language", token(text.language()));
        result.put("precision", token(text.precision()));
        var observations = text.observations() == null ? List.<FixedMediaMaterials.TextObservation>of() : text.observations();
        result.put("observationsCount", observations.size());
        var present = observations.stream().filter(Objects::nonNull).toList();
        result.put("validObservationsCount", present.stream().filter(observation -> "VALID".equals(observation.status())
                && observation.normalizedText() != null && !observation.normalizedText().isBlank()).count());
        result.put("firstStartMs", present.isEmpty() ? null : present.stream().mapToLong(FixedMediaMaterials.TextObservation::startMs).min().orElseThrow());
        result.put("lastEndMs", present.isEmpty() ? null : present.stream().mapToLong(FixedMediaMaterials.TextObservation::endMs).max().orElseThrow());
        result.put("observationsSha256", FixedMaterialFingerprint.sha256(JSON.writeValueAsBytes(observations)));
        result.put("originalSha256", text.original() == null ? null : FixedMaterialFingerprint.sha256(text.original()));
        if ("ASR".equals(text.kind()) && text.processing() != null) {
            result.put("asrProvider", token(text.processing().provider()));
            result.put("asrModel", token(text.processing().model()));
            result.put("asrIntegrity", token(text.processing().integrity()));
        }
        return result;
    }

    private static List<Map<String, Object>> calls(Connection connection, long id) throws Exception {
        List<Map<String, Object>> result = new ArrayList<>();
        try (var statement = connection.prepareStatement("SELECT category, state, COUNT(*) FROM analysis_model_calls "
                + "WHERE media_id=? AND deleted=0 GROUP BY category, state ORDER BY category, state")) {
            statement.setLong(1, id);
            statement.setQueryTimeout(15);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) result.add(Map.of("category", token(rows.getString(1)), "state", token(rows.getString(2)), "count", rows.getLong(3)));
            }
        }
        return result;
    }

    private static Map<String, Object> identity(FixedMediaMaterials.InputIdentity identity) {
        if (identity == null) return null;
        var result = new LinkedHashMap<String, Object>();
        result.put("platform", token(identity.platform()));
        result.put("sourceSha256", digest(identity.sourceSha256()));
        result.put("videoId", token(identity.videoId()));
        result.put("part", identity.part());
        result.put("memberId", token(identity.memberId()));
        return result;
    }

    private static Map<String, Object> sourceIdentity(JsonNode identity) {
        var result = new LinkedHashMap<String, Object>();
        for (String name : List.of("sourceType", "platform", "videoId", "memberId")) result.put(name, token(value(identity, name)));
        result.put("part", identity.path("part").isIntegralNumber() ? identity.path("part").intValue() : null);
        return result;
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException();
        return value;
    }

    private static String value(JsonNode node, String field) { return node.path(field).isNull() || node.path(field).isMissingNode() ? null : node.path(field).asText(); }
    private static String token(String value) { return value == null ? null : value.matches("[A-Za-z0-9_./:-]{0,160}") ? value : "UNRECOGNIZED"; }
    private static String digest(String value) { return value != null && value.matches("[0-9a-f]{64}") ? value : null; }
    private static String hashText(String value) { return value == null ? null : FixedMaterialFingerprint.sha256(value.getBytes(StandardCharsets.UTF_8)); }
    private static void require(boolean condition, String reason) { if (!condition) throw new InspectionFailure(reason); }
    private record Row(String fingerprint, String attemptId, String adoption, String sourceIdentity, String manifest) { }
    private static final class InspectionFailure extends RuntimeException {
        private final String reason;
        private InspectionFailure(String reason) { this.reason = reason; }
    }
}
