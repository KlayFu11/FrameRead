package com.example.server.service;

import com.example.server.dto.EvidenceSearchResult;
import com.example.server.dto.MediaCleanupResource;
import com.example.server.dto.RetrievalBinding;
import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoEvidenceHit;
import com.example.server.dto.VideoRetrievalIntent;
import com.example.server.utils.DeepSeekUtils;
import com.example.server.utils.EmbeddingUtils;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 查询感知的视频证据检索：语义召回负责“说了什么”，OCR 通道负责“画面写了什么”。 */
@Service
public class VideoEvidenceRetrievalService {

    private static final int TOP_K = 3;
    private static final int MAX_USER_HITS = 8;
    private static final int MAX_SNIPPET_LENGTH = 180;
    private static final int MAX_RERANK_CANDIDATES = 24;
    private static final int MAX_RERANK_TEXT_CHARS = 12_000;

    private final DeepSeekUtils deepSeekUtils;
    private final EmbeddingUtils embeddingUtils;
    private final QdrantVectorStore vectorStore;
    private final AgentTelemetry telemetry;
    private final MediaLifecycleService lifecycle;

    public VideoEvidenceRetrievalService(DeepSeekUtils deepSeekUtils,
                                         EmbeddingUtils embeddingUtils,
                                         QdrantVectorStore vectorStore,
                                         AgentTelemetry telemetry,
                                         MediaLifecycleService lifecycle) {
        this.deepSeekUtils = deepSeekUtils;
        this.embeddingUtils = embeddingUtils;
        this.vectorStore = vectorStore;
        this.telemetry = telemetry;
        this.lifecycle = lifecycle;
    }

    /** 兼容旧调用方：主 Agent 取覆盖性上下文，不把它当作精确证据命中。 */
    public List<VideoContext.VideoSegment> retrieve(Long mediaId, String goal, List<VideoChunk> chunks) {
        return rank(null, mediaId, goal, chunks, true).stream().map(ScoredSegment::segment).toList();
    }

    /** 明确的概览路由；它允许覆盖性上下文，不代表用户精确证据命中。 */
    public List<VideoContext.VideoSegment> retrieveOverview(Long mediaId,
                                                            String goal,
                                                            List<VideoChunk> chunks) {
        return retrieveOverviewLocal(goal, chunks);
    }

    /** 生产概览降级只消费本地快照，不访问旧的 media-only Qdrant point。 */
    public List<VideoContext.VideoSegment> retrieveOverviewLocal(String goal,
                                                                 List<VideoChunk> chunks) {
        return rank(null, null, goal, chunks, true).stream().map(ScoredSegment::segment).toList();
    }

    public List<VideoContext.VideoSegment> retrieve(RetrievalBinding binding, String goal, List<VideoChunk> chunks) {
        return retrieveOverview(binding, goal, chunks);
    }

    public List<VideoContext.VideoSegment> retrieveOverview(RetrievalBinding binding,
                                                            String goal,
                                                            List<VideoChunk> chunks) {
        return rank(binding, binding.mediaId(), goal, chunks, true).stream().map(ScoredSegment::segment).toList();
    }

    /** 精确证据查询；无有效匹配时返回空列表。 */
    public List<VideoEvidenceHit> search(Long mediaId, String query, List<VideoChunk> chunks) {
        return searchDetailed(null, mediaId, query, null, chunks).hits();
    }

    /** 精确查询本地降级入口，不访问旧的 media-only Qdrant point。 */
    public EvidenceSearchResult searchDetailedLocal(String query,
                                                    VideoContext context,
                                                    List<VideoChunk> chunks) {
        return searchDetailedInternal(null, null, query, context, chunks);
    }

    public EvidenceSearchResult searchDetailed(RetrievalBinding binding,
                                               Long mediaId,
                                               String query,
                                               VideoContext context,
                                               List<VideoChunk> chunks) {
        Long effectiveMediaId = mediaId == null && binding != null ? binding.mediaId() : mediaId;
        return searchDetailedInternal(binding, effectiveMediaId, query, context, chunks);
    }

    private EvidenceSearchResult searchDetailedInternal(RetrievalBinding binding,
                                                        Long mediaId,
                                                        String query,
                                                        VideoContext context,
                                                        List<VideoChunk> chunks) {
        RankResult ranked = rankWithStatus(binding, mediaId, query, chunks, false);
        List<VideoEvidenceHit> hits = ranked.segments().stream().limit(MAX_USER_HITS)
                .map(result -> toHit(result, context, binding)).toList();
        List<String> warnings = new ArrayList<>(ranked.warnings());
        if (hits.isEmpty()) warnings.add("NO_MATCH");
        String mode = ranked.vectorAvailable() ? "HYBRID" : "LOCAL_KEYWORD";
        return new EvidenceSearchResult(hits, mode, warnings);
    }

    private List<ScoredSegment> rank(RetrievalBinding binding,
                                     Long mediaId,
                                     String goal,
                                     List<VideoChunk> chunks,
                                     boolean overview) {
        return rankWithStatus(binding, mediaId, goal, chunks, overview).segments();
    }

    private RankResult rankWithStatus(RetrievalBinding binding,
                                      Long mediaId,
                                      String goal,
                                      List<VideoChunk> chunks,
                                      boolean overview) {
        if (chunks == null || chunks.isEmpty() || goal == null || goal.isBlank()) {
            return new RankResult(List.of(), false, List.of());
        }
        VideoRetrievalIntent intent = retrievalIntent(goal);
        List<Double> queryEmbedding = embed(intent.semanticQuery());
        VectorLookup vectors = vectorScores(binding, mediaId, queryEmbedding);
        List<ScoredChunk> rankedChunks = chunks.stream()
                .map(chunk -> new ScoredChunk(chunk, score(intent, queryEmbedding, vectors.scores(), chunk)))
                .sorted(Comparator.comparingDouble(ScoredChunk::score).reversed()
                        .thenComparingLong(result -> result.chunk().startTime())).toList();
        List<ScoredChunk> candidateChunks = rankedChunks;
        if (!candidateChunks.isEmpty()) {
            telemetry.valueCurrent("retrievalTopScore", candidateChunks.get(0).score());
            telemetry.incrementCurrent("retrievalChunks", candidateChunks.size());
        }
        Comparator<ScoredSegment> segmentOrder = overview
                ? Comparator.comparingLong((ScoredSegment result) -> result.segment().startMs())
                : Comparator.comparingDouble(ScoredSegment::score).reversed()
                        .thenComparingLong(result -> result.segment().startMs());
        List<ScoredSegment> candidates = candidateChunks.stream()
                .flatMap(chunk -> chunk.chunk().rawSegments().stream()
                        .map(segment -> scoreSegment(intent, chunk.score(), segment)))
                .sorted(segmentOrder)
                .toList();
        List<String> warnings = new ArrayList<>(vectors.warnings());
        List<ScoredSegment> segments = overview
                ? candidates.stream().filter(result -> hasEvidence(result.segment())).toList()
                : exactMatches(goal, candidates, !queryEmbedding.isEmpty(), warnings);
        if (queryEmbedding.isEmpty()) warnings.add("EMBEDDING_UNAVAILABLE");
        return new RankResult(segments, vectors.available(), warnings);
    }

    private List<ScoredSegment> exactMatches(String query, List<ScoredSegment> candidates,
                                             boolean semanticAvailable, List<String> warnings) {
        List<ScoredSegment> semanticCandidates = new ArrayList<>();
        int usedChars = 0;
        if (semanticAvailable) {
            for (ScoredSegment candidate : candidates) {
                if (isExactMatch(candidate) || !hasTextEvidence(candidate.segment())) continue;
                int size = candidate.segment().transcript().length()
                        + normalizedOcrTexts(candidate.segment()).stream().mapToInt(String::length).sum();
                if (usedChars + size > MAX_RERANK_TEXT_CHARS) continue;
                semanticCandidates.add(candidate);
                usedChars += size;
                if (semanticCandidates.size() == MAX_RERANK_CANDIDATES) break;
            }
        }
        java.util.Set<ScoredSegment> semanticMatches = new java.util.HashSet<>();
        if (!semanticCandidates.isEmpty()) {
            try {
                List<Integer> indices = deepSeekUtils.matchRetrievalCandidates(query,
                        semanticCandidates.stream().map(ScoredSegment::segment).toList());
                if (indices == null || indices.stream().anyMatch(index -> index == null
                        || index < 0 || index >= semanticCandidates.size())) {
                    throw new IllegalStateException("检索重排返回无效候选索引");
                }
                indices.forEach(index -> semanticMatches.add(semanticCandidates.get(index)));
            } catch (RuntimeException error) {
                propagateProviderFailure(error);
                telemetry.incrementCurrent("retrievalRerankFallbacks", 1);
                warnings.add("RERANK_UNAVAILABLE");
            }
        }
        return candidates.stream().filter(candidate -> isExactMatch(candidate)
                || semanticMatches.contains(candidate)).toList();
    }

    /** 兼容 S4 资源测试；新快照构建应使用带绑定的重载。 */
    public void index(Long mediaId, List<VideoChunk> chunks) {
        String token = lifecycle.reserveResource(mediaId,
                new MediaCleanupResource("VECTOR", String.valueOf(mediaId)), Duration.ofSeconds(120));
        try {
            vectorStore.upsert(mediaId, chunks);
            telemetry.incrementCurrent("vectorStoreWrites", chunks.size());
        } catch (RuntimeException e) {
            propagateProviderFailure(e);
            telemetry.incrementCurrent("vectorStoreFallbacks", 1);
        } finally {
            lifecycle.settleResource(mediaId, token);
        }
    }

    private double score(VideoRetrievalIntent intent, List<Double> queryEmbedding,
                         Map<String, Double> vectorScores, VideoChunk chunk) {
        Double remoteScore = vectorScores.get(chunkKey(chunk));
        double semanticScore = remoteScore == null ? cosine(queryEmbedding, chunk.embedding()) : remoteScore;
        return semanticScore * 0.6 + termScore(intent.keywords(), searchableText(chunk)) * 0.25
                + termScore(intent.visualKeywords(), visualText(chunk)) * 0.15;
    }

    private VectorLookup vectorScores(RetrievalBinding binding, Long mediaId, List<Double> queryEmbedding) {
        Map<String, Double> scores = new LinkedHashMap<>();
        if (queryEmbedding.isEmpty() || mediaId == null) return new VectorLookup(scores, false, List.of());
        if (!vectorStore.enabled()) return new VectorLookup(scores, false, List.of("VECTOR_UNAVAILABLE"));
        try {
            List<QdrantVectorStore.VectorHit> hits = binding == null
                    ? vectorStore.search(mediaId, queryEmbedding, TOP_K * 2)
                    : vectorStore.search(binding, queryEmbedding, TOP_K * 2);
            // 已发布的点集不会因为相关性低就不返回候选；空结果显示索引缺失或被过滤。
            if (hits.isEmpty()) return new VectorLookup(scores, false, List.of("VECTOR_UNAVAILABLE"));
            hits.forEach(hit -> scores.put(hit.startMs() + ":" + hit.endMs(), hit.score()));
            return new VectorLookup(scores, true, List.of());
        } catch (RuntimeException e) {
            propagateProviderFailure(e);
            telemetry.incrementCurrent("vectorStoreFallbacks", 1);
            return new VectorLookup(scores, false, List.of("VECTOR_UNAVAILABLE"));
        }
    }

    private ScoredSegment scoreSegment(VideoRetrievalIntent intent, double chunkScore,
                                       VideoContext.VideoSegment segment) {
        String ocrText = String.join(" ", normalizedOcrTexts(segment));
        double transcriptScore = termScore(intent.keywords(), segment.transcript());
        // planRetrieval 允许 visualKeywords 为空；关键词字面命中 OCR 也必须成为精确匹配。
        double visualScore = Math.max(termScore(intent.visualKeywords(), ocrText),
                termScore(intent.keywords(), ocrText));
        return new ScoredSegment(segment, chunkScore * 0.55 + transcriptScore * 0.25 + visualScore * 0.20,
                transcriptScore, visualScore);
    }

    private VideoEvidenceHit toHit(ScoredSegment result, VideoContext context, RetrievalBinding binding) {
        VideoContext.VideoSegment segment = result.segment();
        List<String> ocrTexts = normalizedOcrTexts(segment);
        boolean hasTranscript = !segment.transcript().isBlank();
        boolean hasOcr = !ocrTexts.isEmpty();
        // 旧六参 API 没有上下文，只能保持 ASR 兼容；带 legacy context 的新路径不能伪造 ASR 来源。
        String textKind = context == null ? "ASR"
                : context.binding() == null ? "LEGACY_UNKNOWN"
                : context.binding().textSourceKind().toUpperCase(Locale.ROOT);
        String source = sourceKind(textKind, hasTranscript, hasOcr);
        String ocrText = String.join(" ", ocrTexts);
        String preferred = result.visualScore() > result.transcriptScore() ? ocrText : segment.transcript();
        if (preferred.isBlank()) preferred = hasOcr ? ocrText : segment.transcript();
        String precision = context == null || context.binding() == null ? "UNKNOWN" : context.binding().timePrecision();
        if (context != null && context.binding() != null && segment.startMs() == segment.endMs()) precision = "FRAME_PTS";
        List<String> frames = publicFrames(segment.evidenceFrames());
        return new VideoEvidenceHit(segment.startMs(), segment.endMs(), source,
                abbreviate(preferred.isBlank() ? "该时间段暂无可展示文本" : preferred), segment.transcript(), ocrTexts,
                precision, frames, evidenceId(binding, segment, source));
    }

    private String sourceKind(String textKind, boolean hasTranscript, boolean hasOcr) {
        if (hasTranscript && hasOcr) {
            if (textKind.equals("PLATFORM_SUBTITLE")) return "PLATFORM_SUBTITLE+OCR";
            return textKind.equals("ASR") ? "ASR+OCR" : "LEGACY_UNKNOWN";
        }
        if (hasOcr) return "OCR";
        if (hasTranscript) return textKind.equals("PLATFORM_SUBTITLE") ? "PLATFORM_SUBTITLE"
                : textKind.equals("ASR") ? "ASR" : "LEGACY_UNKNOWN";
        return "LEGACY_UNKNOWN";
    }

    private List<String> publicFrames(List<String> frames) {
        if (frames == null) return List.of();
        return frames.stream().filter(this::isPublicFrameLink).distinct().toList();
    }

    private boolean isPublicFrameLink(String frame) {
        if (frame == null) return false;
        String prefix = frame.startsWith("/media/frame/") ? "/media/frame/"
                : frame.startsWith("/api/media/frame/") ? "/api/media/frame/" : null;
        if (prefix == null) return false;
        String path = frame.substring(prefix.length());
        return !path.isBlank() && !path.startsWith("/") && !path.contains("..");
    }

    private boolean hasEvidence(VideoContext.VideoSegment segment) {
        return segment != null && (!segment.transcript().isBlank() || !normalizedOcrTexts(segment).isEmpty()
                || !publicFrames(segment.evidenceFrames()).isEmpty());
    }

    private boolean isExactMatch(ScoredSegment result) {
        // 块摘要和余弦只负责召回，不能把同块其他原文冒充问题命中。
        return hasTextEvidence(result.segment())
                && (result.transcriptScore() > 0 || result.visualScore() > 0);
    }

    private boolean hasTextEvidence(VideoContext.VideoSegment segment) {
        return segment != null && (!segment.transcript().isBlank() || !normalizedOcrTexts(segment).isEmpty());
    }

    private String searchableText(VideoChunk chunk) {
        return String.join(" ", chunk.segmentSummary(), String.join(" ", chunk.keywords()),
                chunk.rawSegments().stream().map(VideoContext.VideoSegment::transcript)
                        .collect(java.util.stream.Collectors.joining(" ")));
    }

    private String visualText(VideoChunk chunk) {
        return chunk.rawSegments().stream().flatMap(segment -> normalizedOcrTexts(segment).stream())
                .collect(java.util.stream.Collectors.joining(" "));
    }

    private List<String> normalizedOcrTexts(VideoContext.VideoSegment segment) {
        return segment.ocrTexts().stream().filter(java.util.Objects::nonNull).map(String::trim)
                .filter(text -> !text.isBlank()).distinct().toList();
    }

    private double termScore(List<String> terms, String content) {
        String normalizedContent = normalize(content);
        List<String> normalizedTerms = terms.stream().map(this::normalize).filter(term -> !term.isBlank())
                .distinct().toList();
        long matched = normalizedTerms.stream().filter(normalizedContent::contains).count();
        return normalizedTerms.isEmpty() ? 0 : (double) matched / normalizedTerms.size();
    }

    private double cosine(List<Double> left, List<Double> right) {
        if (left.size() != right.size() || left.isEmpty()) return 0;
        double dot = 0, leftLength = 0, rightLength = 0;
        for (int i = 0; i < left.size(); i++) {
            dot += left.get(i) * right.get(i);
            leftLength += left.get(i) * left.get(i);
            rightLength += right.get(i) * right.get(i);
        }
        if (leftLength == 0 || rightLength == 0) return 0;
        return dot / (Math.sqrt(leftLength) * Math.sqrt(rightLength));
    }

    private VideoRetrievalIntent retrievalIntent(String goal) {
        try {
            VideoRetrievalIntent intent = deepSeekUtils.planRetrieval(goal);
            if (intent != null && !intent.semanticQuery().isBlank()) return intent;
        } catch (RuntimeException e) {
            propagateProviderFailure(e);
            telemetry.incrementCurrent("retrievalIntentFallbacks", 1);
        }
        return new VideoRetrievalIntent(goal, fallbackTerms(goal), fallbackTerms(goal));
    }

    private List<Double> embed(String text) {
        try {
            return embeddingUtils.embed(text);
        } catch (RuntimeException e) {
            propagateProviderFailure(e);
            telemetry.incrementCurrent("embeddingFallbacks", 1);
            return List.of();
        }
    }

    private void propagateProviderFailure(RuntimeException error) {
        RetrievalSnapshotService.rethrowTerminal(error);
    }

    private String chunkKey(VideoChunk chunk) { return chunk.startTime() + ":" + chunk.endTime(); }

    private List<String> fallbackTerms(String query) {
        if (query == null || query.isBlank()) return List.of();
        List<String> terms = java.util.Arrays.stream(query.trim().split("[\\s，。！？、,.;:：；!?]+"))
                .map(String::trim).filter(term -> term.length() >= 2).distinct().limit(8).toList();
        return terms.isEmpty() ? List.of(query.trim()) : terms;
    }

    private String normalize(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
    }

    private String abbreviate(String value) {
        String normalized = value == null ? "" : value.replaceAll("\\s+", " ").trim();
        return normalized.length() <= MAX_SNIPPET_LENGTH ? normalized : normalized.substring(0, MAX_SNIPPET_LENGTH) + "...";
    }

    private String evidenceId(RetrievalBinding binding, VideoContext.VideoSegment segment, String source) {
        String base = (binding == null ? "legacy" : binding.generation()) + ":" + segment.startMs() + ":"
                + segment.endMs() + ":" + source + ":" + segment.transcript() + ":" + String.join("|", segment.ocrTexts());
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(base.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(64);
            for (byte value : digest) result.append(String.format("%02x", value));
            return result.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private record ScoredChunk(VideoChunk chunk, double score) { }
    private record ScoredSegment(VideoContext.VideoSegment segment, double score,
                                 double transcriptScore, double visualScore) { }
    private record VectorLookup(Map<String, Double> scores, boolean available, List<String> warnings) { }
    private record RankResult(List<ScoredSegment> segments, boolean vectorAvailable, List<String> warnings) { }
}
