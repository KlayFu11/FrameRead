package com.example.server.utils;

import com.example.server.dto.AnalysisMode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

public final class AnalysisTaskKeys {

    private static final Pattern MD5_PATTERN = Pattern.compile("[a-fA-F0-9]{32}");

    private AnalysisTaskKeys() {
    }

    public static String normalizeContentHash(Long mediaId, String contentHash) {
        if (contentHash != null && MD5_PATTERN.matcher(contentHash).matches()) {
            return contentHash.toLowerCase(Locale.ROOT);
        }
        return "media-" + mediaId;
    }

    public static String goalDigest(String goal) {
        return sha256(normalizeGoal(goal));
    }

    /** 用于已有媒体分区的目标级命名空间。 */
    public static String goalDigest(String goal, AnalysisMode mode) {
        return "v2:" + actualMode(mode).name() + ":" + goalDigest(goal);
    }

    public static Scope scope(Long mediaId, String goal, AnalysisMode mode) {
        return new Scope(mediaId, goal, mode);
    }

    public record Scope(Long mediaId, String goal, AnalysisMode mode) {
        public Scope {
            Objects.requireNonNull(mediaId, "analysis media id is required");
            goal = normalizeGoal(goal);
            mode = actualMode(mode);
        }

        public String namespace() {
            return goalDigest(goal, mode);
        }

        public String key() {
            return "v2:" + mediaId + ":" + mode.name() + ":" + goalDigest(goal);
        }
    }

    /** 仅用于根据旧载荷中的目标证明报告归属。 */
    public static String legacyGoalDigest(String goal, AnalysisMode mode) {
        String normalized = normalizeGoal(goal);
        if (actualMode(mode) == AnalysisMode.GENERAL) return sha256(normalized);
        return sha256(mode.name() + '\u241F' + normalized);
    }

    private static String normalizeGoal(String goal) {
        String normalized = goal == null ? "" : goal.trim();
        if (normalized.isBlank()) {
            throw new IllegalArgumentException("analysis goal is required");
        }
        return normalized;
    }

    private static AnalysisMode actualMode(AnalysisMode mode) {
        return mode == null ? AnalysisMode.GENERAL : mode;
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    public static String active(String contentHash, String goalDigest) {
        return "analysis:active:" + contentHash + ":" + goalDigest;
    }

    /** Submission, retry and revision ownership belongs to a media record, not shared content. */
    public static String mediaScope(Long mediaId) {
        return "media-" + mediaId;
    }

    public static String lock(String contentHash, String goalDigest) {
        return "lock:analysis:" + contentHash + ":" + goalDigest;
    }

    public static String completed(String contentScope, String goalDigest) {
        return "analysis:completed:" + contentScope + ":" + goalDigest;
    }

    public static String attempts(String contentScope, String goalDigest) {
        return "analysis:attempts:" + contentScope + ":" + goalDigest;
    }

    /**
     * 内容级预处理的归属键：记录哪个 mediaId already 产出过该内容的 VideoContext。
     * ASR/OCR 只取决于视频内容本身，与用户目标无关，因此按 contentHash 而非 goal 复用。
     */
    public static String contextOwner(String contentHash) {
        return "analysis:context-owner:" + contentHash;
    }

    /**
     * 内容级预处理锁：同一视频被不同目标同时提交时，只允许一个消费者真正跑 ASR/OCR，
     * 其余等待后直接复用，避免重复烧算力与第三方额度。
     */
    public static String contextLock(String contentHash) {
        return "lock:analysis-context:" + contentHash;
    }
}
