package com.example.server.service;

import com.example.server.dto.FixedMediaMaterials.*;
import com.example.server.exception.SourceException;
import com.example.server.service.source.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;

@Service
public class SubtitleSelectionService {
    private final SourceSubtitleService source;
    private final ObjectMapper json;
    @Value("${materials.subtitle.total-seconds:120}") private long totalSeconds = 120;
    @Value("${materials.subtitle.track-seconds:30}") private long trackSeconds = 30;
    @Value("${materials.subtitle.original-max-bytes:16777216}") private int originalMaxBytes = 16 * 1024 * 1024;
    @Value("${materials.subtitle.decoded-max-bytes:16777216}") private int decodedMaxBytes = 16 * 1024 * 1024;
    private static final Pattern TIMING = Pattern.compile("^(\\S+)\\s+-->\\s+(\\S+)(?:\\s+.*)?$");

    public SubtitleSelectionService(SourceSubtitleService source, ObjectMapper json) {
        this.source = source;
        this.json = json;
    }

    public TextMaterial select(SourceIdentity identity, Path workDir) {
        return select(identity, workDir, () -> { });
    }

    /** 在调用方持有的材料租约有效期间选择字幕，失权不能被降级为普通轨道失败。 */
    public TextMaterial select(SourceIdentity identity, Path workDir, Runnable guard) {
        Objects.requireNonNull(guard, "guard");
        if (identity == null || !("YOUTUBE".equals(identity.sourceType()) || "BILIBILI".equals(identity.sourceType()))) return empty(List.of());
        Instant deadline = Instant.now().plusSeconds(totalSeconds);
        List<TrackAttempt> attempts = new ArrayList<>();
        List<SubtitleCandidate> candidates;
        guard.run();
        try {
            candidates = source.list(identity, workDir, deadline).stream().sorted(Comparator
                    .comparingInt((SubtitleCandidate c) -> typeRank(c.type()))
                    .thenComparingInt(c -> languageRank(c.language()))
                    .thenComparing(SubtitleCandidate::id, Comparator.nullsLast(Comparator.naturalOrder()))
                    .thenComparing(SubtitleCandidate::format, Comparator.nullsLast(Comparator.naturalOrder()))).toList();
        } catch (FixedMaterialStore.MaterialCoordinationException coordination) {
            throw coordination;
        } catch (RuntimeException failure) {
            guard.run();
            attempts.add(new TrackAttempt("", "ENUMERATION_FAILED", diagnostic(failure, "ENUMERATION_FAILED")));
            return empty(attempts);
        }
        for (SubtitleCandidate candidate : candidates) {
            if (!Instant.now().isBefore(deadline) || Thread.currentThread().isInterrupted()) break;
            Instant trackDeadline = Instant.now().plusSeconds(trackSeconds);
            if (trackDeadline.isAfter(deadline)) trackDeadline = deadline;
            guard.run();
            try {
                SubtitleOriginal original = source.fetch(candidate, trackDeadline);
                byte[] bytes = original.bytes();
                if (bytes.length == 0 || bytes.length > originalMaxBytes) throw new IllegalArgumentException("subtitle size");
                String decoded = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
                if (decoded.getBytes(StandardCharsets.UTF_8).length > decodedMaxBytes) throw new IllegalArgumentException("decoded size");
                List<TextObservation> observations = parse(decoded, original.format(), trackDeadline);
                if (!Instant.now().isBefore(trackDeadline) || observations.isEmpty()) throw new IllegalArgumentException("empty or expired subtitle");
                guard.run();
                attempts.add(new TrackAttempt(candidate.id(), "ADOPTED"));
                return new TextMaterial("SUBTITLE", candidate.language(), candidate.type(), "CUE", original.format(), bytes,
                        List.copyOf(observations), List.copyOf(attempts));
            } catch (FixedMaterialStore.MaterialCoordinationException coordination) {
                throw coordination;
            } catch (Exception failure) {
                guard.run();
                attempts.add(new TrackAttempt(candidate.id(), "REJECTED", diagnostic(failure, "INVALID_SUBTITLE")));
            }
        }
        guard.run();
        return empty(attempts);
    }

    private List<TextObservation> parse(String content, String format, Instant deadline) throws Exception {
        List<TextObservation> result = new ArrayList<>();
        String normalizedFormat = format == null ? "" : format.toLowerCase(Locale.ROOT);
        if (normalizedFormat.equals("json") || normalizedFormat.equals("json3")) {
            JsonNode root = readSingleJson(content);
            JsonNode cues = normalizedFormat.equals("json") ? root.path("body") : root.path("events");
            if (!cues.isArray()) throw new IllegalArgumentException("missing cues");
            for (JsonNode cue : cues) {
                checkDeadline(deadline);
                if (normalizedFormat.equals("json")) {
                    add(result, milliseconds(cue.get("from"), 1000), milliseconds(cue.get("to"), 1000), requiredText(cue.get("content")));
                } else {
                    // json3 的窗口配置事件没有文本，不能当作虚构的空 cue。
                    if (!cue.has("segs")) continue;
                    if (!cue.path("segs").isArray()) throw new IllegalArgumentException("invalid segments");
                    StringBuilder text = new StringBuilder();
                    for (JsonNode segment : cue.path("segs")) text.append(requiredText(segment.get("utf8")));
                    long start = milliseconds(cue.get("tStartMs"), 1);
                    long duration = milliseconds(cue.get("dDurationMs"), 1);
                    add(result, start, Math.addExact(start, duration), text.toString());
                }
            }
        } else if (normalizedFormat.equals("vtt") || normalizedFormat.equals("srt")) {
            String clean = content.replace("\r\n", "\n").replace('\r', '\n');
            if (clean.startsWith("\uFEFF")) clean = clean.substring(1);
            for (String block : clean.split("\n[\\t ]*\n")) {
                checkDeadline(deadline);
                String[] lines = block.split("\n", -1);
                if (lines.length == 0 || block.isBlank()) continue;
                String first = lines[0].trim();
                if (normalizedFormat.equals("vtt") && (first.startsWith("WEBVTT") || first.equals("STYLE")
                        || first.equals("REGION") || first.equals("NOTE") || first.startsWith("NOTE "))) continue;
                int index = lines[0].contains("-->") ? 0 : 1;
                if (index >= lines.length) throw new IllegalArgumentException("invalid cue");
                var matcher = TIMING.matcher(lines[index].trim());
                if (!matcher.matches()) throw new IllegalArgumentException("invalid timing");
                String raw = String.join("\n", Arrays.copyOfRange(lines, index + 1, lines.length));
                if (raw.endsWith("\n")) raw = raw.substring(0, raw.length() - 1);
                add(result, timestamp(matcher.group(1)), timestamp(matcher.group(2)), raw);
            }
        } else throw new IllegalArgumentException("unsupported subtitle format");
        validateCueOrder(result);
        long decodedBytes = 0;
        for (TextObservation observation : result) {
            decodedBytes += observation.rawText().getBytes(StandardCharsets.UTF_8).length;
            if (decodedBytes > decodedMaxBytes) throw new IllegalArgumentException("decoded size");
        }
        return result;
    }

    private static void validateCueOrder(List<TextObservation> observations) {
        long previousStart = -1;
        for (TextObservation observation : observations) {
            if (observation.startMs() < previousStart) throw new IllegalArgumentException("non-monotonic cue");
            previousStart = observation.startMs();
        }
    }

    private JsonNode readSingleJson(String content) throws Exception {
        try (var parser = json.createParser(content)) {
            JsonNode root = json.readTree(parser);
            if (parser.nextToken() != null) throw new IllegalArgumentException("trailing json");
            return root;
        }
    }

    private static void add(List<TextObservation> output, long start, long end, String text) {
        if (start < 0 || end <= start) throw new IllegalArgumentException("invalid cue interval");
        String normalized = normalize(text);
        if (normalized.isBlank()) throw new IllegalArgumentException("empty cue");
        output.add(new TextObservation(start, end, text, normalized, "CUE", "VALID"));
    }

    public static String normalize(String text) {
        if (text == null) return "";
        StringBuilder plain = new StringBuilder(text.length());
        for (int index = 0; index < text.length();) {
            int opening = text.indexOf('<', index);
            if (opening < 0) { plain.append(text, index, text.length()); break; }
            int closing = text.indexOf('>', opening + 1);
            // 未闭合标签只扫描一次，避免大轨道上的正则回溯耗尽预算。
            if (closing < 0) { plain.append(text, index, text.length()); break; }
            plain.append(text, index, opening);
            index = closing + 1;
        }
        return plain.toString().replace("&amp;", "&")
                .replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ")
                .replaceAll("[\\s\\p{Z}]+", " ").trim();
    }

    private static String requiredText(JsonNode node) {
        if (node == null || !node.isTextual()) throw new IllegalArgumentException("missing text");
        return node.textValue();
    }

    private static long milliseconds(JsonNode node, int factor) {
        if (node == null || !node.isNumber() || !Double.isFinite(node.doubleValue()) || node.doubleValue() < 0)
            throw new IllegalArgumentException("invalid time");
        return node.decimalValue().multiply(java.math.BigDecimal.valueOf(factor)).setScale(0, java.math.RoundingMode.HALF_UP).longValueExact();
    }

    private static long timestamp(String value) {
        if (!value.matches("(?:\\d{2,}:)?\\d{2}:\\d{2}[.,]\\d{3}")) throw new IllegalArgumentException("invalid timestamp");
        String[] pieces = value.replace(',', '.').split(":");
        int minute = Integer.parseInt(pieces[pieces.length - 2]);
        double seconds = Double.parseDouble(pieces[pieces.length - 1]);
        if (minute >= 60 || seconds >= 60) throw new IllegalArgumentException("invalid timestamp");
        long hours = pieces.length == 3 ? Long.parseLong(pieces[0]) : 0;
        return Math.addExact(Math.addExact(Math.multiplyExact(hours, 3_600_000), minute * 60_000L), Math.round(seconds * 1000));
    }

    private static void checkDeadline(Instant deadline) {
        if (!Instant.now().isBefore(deadline) || Thread.currentThread().isInterrupted()) throw new IllegalArgumentException("subtitle deadline");
    }
    private static int typeRank(String value) {
        return "manual".equalsIgnoreCase(value) ? 0 : ("auto".equalsIgnoreCase(value) || "automatic".equalsIgnoreCase(value)) ? 1 : 2;
    }
    private static int languageRank(String value) {
        String language = value == null ? "" : value.toLowerCase(Locale.ROOT);
        return language.equals("zh") || language.startsWith("zh-") || language.startsWith("zh_") ? 0
                : language.equals("en") || language.startsWith("en-") || language.startsWith("en_") ? 1 : 2;
    }
    private static TextMaterial empty(List<TrackAttempt> attempts) {
        return new TextMaterial("NONE", null, null, "UNKNOWN", null, null, List.of(), List.copyOf(attempts));
    }

    private static String diagnostic(Throwable failure, String fallback) {
        for (Throwable current = failure; current != null && current.getCause() != current; current = current.getCause()) {
            if (current instanceof SourceException source && source.reason() != null && !source.reason().isBlank()) {
                return source.reason();
            }
        }
        return fallback;
    }
}
