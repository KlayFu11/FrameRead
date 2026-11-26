package com.example.server.service;

import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.utils.DeepSeekUtils;
import com.example.server.utils.EmbeddingUtils;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/** 将长视频整理成可持久化、可检索的五分钟知识块。 */
@Service
public class VideoChunkingService {

    private static final long CHUNK_MS = 5 * 60 * 1000L;
    private static final int MAX_SUMMARY_INPUT_CHARS = 12_000;

    private final DeepSeekUtils deepSeekUtils;
    private final EmbeddingUtils embeddingUtils;
    private final AgentTelemetry telemetry;

    public VideoChunkingService(DeepSeekUtils deepSeekUtils,
                                EmbeddingUtils embeddingUtils,
                                AgentTelemetry telemetry) {
        this.deepSeekUtils = deepSeekUtils;
        this.embeddingUtils = embeddingUtils;
        this.telemetry = telemetry;
    }

    public List<VideoChunk> build(List<VideoContext.VideoSegment> segments) {
        List<VideoChunk> chunks = partition(segments);
        List<VideoChunk> summarized = chunks.stream().map(this::summarize).toList();
        return summarized.stream().map(this::vectorize).toList();
    }

    /** 只按固定材料分区，不调用模型或写入任何派生存储。 */
    public List<VideoChunk> partition(List<VideoContext.VideoSegment> segments) {
        if (segments == null || segments.isEmpty()) return List.of();

        List<VideoContext.VideoSegment> orderedSegments = segments.stream()
                .filter(Objects::nonNull)
                .sorted(Comparator.comparingLong(VideoContext.VideoSegment::startMs)
                        .thenComparingLong(VideoContext.VideoSegment::endMs))
                .toList();
        if (orderedSegments.isEmpty()) return List.of();

        List<VideoChunk> chunks = new ArrayList<>();
        for (long start = 0; start <= orderedSegments.get(orderedSegments.size() - 1).startMs(); start += CHUNK_MS) {
            long end = start + CHUNK_MS;
            long chunkStart = start;
            List<VideoContext.VideoSegment> rawSegments = orderedSegments.stream()
                    .filter(segment -> segment.startMs() >= chunkStart && segment.startMs() < end)
                    .toList();
            if (!rawSegments.isEmpty()) {
                chunks.add(new VideoChunk(start, end, "", List.of(), rawSegments, List.of()));
            }
        }
        return List.copyOf(chunks);
    }

    /** 为一个已经分区的块生成摘要和关键词，失败时保留同源原文降级。 */
    public VideoChunk summarize(VideoChunk chunk) {
        List<VideoContext.VideoSegment> segments = boundedSegments(chunk.rawSegments());
        if (segments.isEmpty()) return new VideoChunk(chunk.startTime(), chunk.endTime(), "", List.of(),
                chunk.rawSegments(), chunk.embedding(), "EMPTY");
        VideoChunk.ChunkSummary chunkSummary;
        try {
            chunkSummary = deepSeekUtils.summarizeChunk(segments);
        } catch (RuntimeException e) {
            propagateTerminalFailure(e);
            telemetry.incrementCurrent("summaryFallbacks", 1);
            String rawText = segments.stream()
                    .map(segment -> segment.transcript() + " "
                            + String.join(" ", normalizeTexts(segment.ocrTexts())))
                    .filter(text -> !text.isBlank())
                    .collect(java.util.stream.Collectors.joining(" "));
            String fallbackSummary = rawText.length() <= 500 ? rawText : rawText.substring(0, 500);
            fallbackSummary = fallbackSummary == null ? "" : fallbackSummary;
            return new VideoChunk(chunk.startTime(), chunk.endTime(), fallbackSummary, List.of(),
                    chunk.rawSegments(), chunk.embedding(), "FALLBACK_TEXT");
        }
        List<String> keywords = normalizeTexts(chunkSummary.keywords());
        return new VideoChunk(chunk.startTime(), chunk.endTime(), chunkSummary.segmentSummary(), keywords,
                chunk.rawSegments(), chunk.embedding(), "MODEL");
    }

    /** 为摘要生成向量；向量供应商故障不阻塞同源关键词降级。 */
    public VideoChunk vectorize(VideoChunk chunk) {
        String embeddingText = chunk.segmentSummary() + "\n" + String.join(" ", chunk.keywords());
        try {
            return new VideoChunk(chunk.startTime(), chunk.endTime(), chunk.segmentSummary(), chunk.keywords(),
                    chunk.rawSegments(), embed(embeddingText), chunk.summarySource());
        } catch (RuntimeException e) {
            propagateTerminalFailure(e);
            telemetry.incrementCurrent("embeddingFallbacks", 1);
            return new VideoChunk(chunk.startTime(), chunk.endTime(), chunk.segmentSummary(), chunk.keywords(),
                    chunk.rawSegments(), List.of(), chunk.summarySource());
        }
    }

    private List<Double> embed(String text) {
        return embeddingUtils.embed(text);
    }

    private List<VideoContext.VideoSegment> boundedSegments(List<VideoContext.VideoSegment> segments) {
        List<VideoContext.VideoSegment> bounded = new ArrayList<>();
        int used = 0;
        for (VideoContext.VideoSegment segment : segments) {
            // 只限制模型视图，不截断持久原件或伪造更精细的时间。
            int remaining = MAX_SUMMARY_INPUT_CHARS - used - 128;
            if (remaining <= 0) break;
            String text = segment.transcript().substring(0, Math.min(remaining, segment.transcript().length()));
            remaining -= text.length();
            List<String> ocr = new ArrayList<>();
            for (String word : normalizeTexts(segment.ocrTexts())) {
                if (remaining <= 0) break;
                String kept = word.substring(0, Math.min(remaining, word.length()));
                ocr.add(kept); remaining -= kept.length();
            }
            if (text.isBlank() && ocr.isEmpty()) continue;
            bounded.add(new VideoContext.VideoSegment(segment.startMs(), segment.endMs(), text, ocr, List.of()));
            used += text.length() + ocr.stream().mapToInt(String::length).sum() + 128;
        }
        return bounded;
    }

    private void propagateTerminalFailure(RuntimeException error) {
        RetrievalSnapshotService.rethrowTerminal(error);
    }

    private List<String> normalizeTexts(List<String> values) {
        if (values == null) return List.of();
        return values.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(value -> !value.isBlank())
                .distinct()
                .toList();
    }
}
