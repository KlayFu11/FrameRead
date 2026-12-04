package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.dto.EvidenceSearchResult;
import com.example.server.dto.RetrievalBinding;
import com.example.server.dto.RetrievalSnapshot;
import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoEvidenceHit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class LongVideoContextService {

    private static final long CHUNK_MS = 5 * 60 * 1000L;
    private static final int MAX_CONTEXT_CHARS = 24_000;

    private final AgentTelemetry telemetry;
    private final VideoChunkingService chunkingService;
    private final VideoEvidenceRetrievalService retrievalService;
    private final RetrievalSnapshotService snapshotService;

    /** 兼容只关注上下文裁剪的既有单元测试；生产装配使用带快照服务的构造。 */
    public LongVideoContextService(AgentTelemetry telemetry,
                                   AgentCheckpointService checkpointService,
                                   VideoChunkingService chunkingService,
                                   VideoEvidenceRetrievalService retrievalService) {
        this(telemetry, checkpointService, chunkingService, retrievalService, null);
    }

    @Autowired
    public LongVideoContextService(AgentTelemetry telemetry,
                                   AgentCheckpointService checkpointService,
                                   VideoChunkingService chunkingService,
                                   VideoEvidenceRetrievalService retrievalService,
                                   RetrievalSnapshotService snapshotService) {
        this.telemetry = telemetry;
        this.chunkingService = chunkingService;
        this.retrievalService = retrievalService;
        this.snapshotService = snapshotService;
    }

    public VideoContext selectRelevant(VideoContext context) {
        return selectRelevant(null, context);
    }

    public VideoContext selectRelevant(Long mediaId, VideoContext context) {
        return selectRelevant(mediaId, context, loadSnapshot(mediaId, context));
    }

    /**
     * 使用分析前已经发布的快照；快照缺失或不再匹配时只在当前固定材料上本地分区。
     * 查询路径不负责生成摘要、向量或持久化派生文档。
     */
    public VideoContext selectRelevant(Long mediaId,
                                       VideoContext context,
                                       RetrievalSnapshot snapshot) {
        if (context.segments().isEmpty()
                || context.segments().get(context.segments().size() - 1).endMs() <= CHUNK_MS) {
            return withinBudget(context, context.segments());
        }

        RetrievalBinding binding = applicableBinding(mediaId, context, snapshot);
        RetrievalBinding remoteBinding = applicableRemoteBinding(binding, snapshot);
        List<VideoChunk> chunks = resolveChunks(context.segments(), snapshot, binding);
        List<VideoContext.VideoSegment> selectedSegments = remoteBinding == null
                ? retrievalService.retrieveOverviewLocal(context.userGoal(), chunks)
                : retrievalService.retrieveOverview(remoteBinding, context.userGoal(), chunks);
        return withinBudget(context, selectedSegments);
    }

    public List<VideoEvidenceHit> searchEvidence(Long mediaId, VideoContext context) {
        if (context == null || context.segments().isEmpty()) return List.of();
        return searchEvidence(mediaId, context, loadSnapshot(mediaId, context));
    }

    public List<VideoEvidenceHit> searchEvidence(Long mediaId,
                                                 VideoContext context,
                                                 RetrievalSnapshot snapshot) {
        if (context == null || context.segments().isEmpty()) return List.of();
        RetrievalBinding binding = applicableBinding(mediaId, context, snapshot);
        RetrievalBinding remoteBinding = applicableRemoteBinding(binding, snapshot);
        List<VideoChunk> chunks = resolveChunks(context.segments(), snapshot, binding);
        return remoteBinding == null
                ? retrievalService.searchDetailedLocal(context.userGoal(), context, chunks).hits()
                : retrievalService.searchDetailed(remoteBinding, remoteBinding.mediaId(), context.userGoal(), context, chunks).hits();
    }

    /** 返回精确证据及检索降级告警；仍只消费已发布快照或本地原始分区。 */
    public EvidenceSearchResult searchDetailed(Long mediaId, VideoContext context) {
        return searchDetailed(mediaId, context, loadSnapshot(mediaId, context));
    }

    public EvidenceSearchResult searchDetailed(Long mediaId,
                                               VideoContext context,
                                               RetrievalSnapshot snapshot) {
        if (context == null || context.segments().isEmpty()) {
            return new EvidenceSearchResult(List.of(), "LOCAL_KEYWORD", List.of("NO_MATCH"));
        }
        RetrievalBinding binding = applicableBinding(mediaId, context, snapshot);
        RetrievalBinding remoteBinding = applicableRemoteBinding(binding, snapshot);
        List<VideoChunk> chunks = resolveChunks(context.segments(), snapshot, binding);
        return remoteBinding == null
                ? retrievalService.searchDetailedLocal(context.userGoal(), context, chunks)
                : retrievalService.searchDetailed(remoteBinding, remoteBinding.mediaId(), context.userGoal(), context, chunks);
    }

    public VideoContext refineForCritique(Long mediaId,
                                          VideoContext fullContext,
                                          VideoContext selectedContext,
                                          AgentState.CriticResult critique) {
        Map<String, VideoContext.VideoSegment> segments = new LinkedHashMap<>();
        List<Long> requiredTimestamps = critique == null ? List.of() : critique.requiredTimestamps();
        fullContext.segments().stream()
                .filter(segment -> requiredTimestamps.stream().anyMatch(timestamp ->
                        nearSegment(timestamp, segment)))
                .forEach(segment -> segments.put(segmentKey(segment), segment));

        String critiqueQuery = critiqueQuery(fullContext.userGoal(), critique);
        VideoContext retryContext = selectRelevant(mediaId, fullContext.withGoal(critiqueQuery));
        retryContext.segments().forEach(segment -> segments.putIfAbsent(segmentKey(segment), segment));
        selectedContext.segments().forEach(segment -> segments.putIfAbsent(segmentKey(segment), segment));
        return withinBudget(fullContext, new ArrayList<>(segments.values()));
    }

    private String critiqueQuery(String goal, AgentState.CriticResult critique) {
        if (critique == null) return goal;
        return String.join("\n",
                goal,
                String.join(" ", critique.feedback() == null ? List.of() : critique.feedback()),
                String.join(" ", critique.missingRequirements() == null ? List.of() : critique.missingRequirements()),
                String.join(" ", critique.unsupportedClaims() == null ? List.of() : critique.unsupportedClaims()));
    }

    private String segmentKey(VideoContext.VideoSegment segment) {
        return segment.startMs() + ":" + segment.endMs();
    }

    private VideoContext withinBudget(VideoContext context,
                                      List<VideoContext.VideoSegment> candidates) {
        List<VideoContext.VideoSegment> ordered = new ArrayList<>(candidates);
        ordered.sort(Comparator.comparingLong(VideoContext.VideoSegment::startMs));
        List<VideoContext.VideoSegment> selected;
        if (characterCount(ordered) <= MAX_CONTEXT_CHARS) {
            selected = ordered;
        } else {
            // 超预算时按时间轴等步长抽样，保证概览覆盖全片而不是只保留前段。
            int step = ordered.size();
            for (int candidateStep = 1; candidateStep <= ordered.size(); candidateStep++) {
                if (sampledCharacterCount(ordered, candidateStep) <= MAX_CONTEXT_CHARS) {
                    step = candidateStep;
                    break;
                }
            }
            selected = new ArrayList<>();
            for (int index = 0; index < ordered.size(); index += step) selected.add(ordered.get(index));
            VideoContext.VideoSegment last = ordered.getLast();
            if (!selected.contains(last)
                    && characterCount(selected) + segmentCharacters(last) <= MAX_CONTEXT_CHARS) {
                selected.add(last);
            }
        }
        telemetry.incrementCurrent("contextSegmentsDropped", ordered.size() - selected.size());
        telemetry.valueCurrent("contextChars", characterCount(selected));
        selected.sort(Comparator.comparingLong(VideoContext.VideoSegment::startMs));
        return context.withSegments(selected);
    }

    private int characterCount(List<VideoContext.VideoSegment> segments) {
        return segments.stream().mapToInt(this::segmentCharacters).sum();
    }

    private int sampledCharacterCount(List<VideoContext.VideoSegment> segments, int step) {
        int total = 0;
        for (int index = 0; index < segments.size(); index += step) total += segmentCharacters(segments.get(index));
        return total;
    }

    private int segmentCharacters(VideoContext.VideoSegment segment) {
        return segment.transcript().length()
                + segment.ocrTexts().stream().mapToInt(String::length).sum();
    }

    private boolean nearSegment(long timestamp, VideoContext.VideoSegment segment) {
        long margin = Math.max(60_000L, segment.endMs() - segment.startMs());
        return timestamp >= Math.max(0, segment.startMs() - margin)
                && timestamp < segment.endMs() + margin;
    }

    private List<VideoChunk> resolveChunks(List<VideoContext.VideoSegment> segments,
                                           RetrievalSnapshot snapshot,
                                           RetrievalBinding binding) {
        if (binding != null && snapshot != null && !snapshot.chunks().isEmpty()) {
            telemetry.incrementCurrent("retrievalSnapshotHits", 1);
            return snapshot.chunks();
        }
        telemetry.incrementCurrent("retrievalLocalPartitions", 1);
        return chunkingService.partition(segments);
    }

    private RetrievalBinding applicableBinding(Long mediaId,
                                               VideoContext context,
                                               RetrievalSnapshot snapshot) {
        if (snapshot == null || snapshot.binding() == null || snapshot.chunks().isEmpty()) return null;
        RetrievalBinding binding = snapshot.binding();
        if (mediaId != null && !mediaId.equals(binding.mediaId())) return null;
        if (context.binding() != null
                && !context.binding().fingerprint().equals(binding.fingerprint())) return null;
        return binding;
    }

    private RetrievalBinding applicableRemoteBinding(RetrievalBinding binding,
                                                     RetrievalSnapshot snapshot) {
        return binding != null && snapshot != null && snapshot.vectorReady() ? binding : null;
    }

    private RetrievalSnapshot loadSnapshot(Long mediaId, VideoContext context) {
        return snapshotService == null || mediaId == null ? null : snapshotService.load(mediaId, context);
    }

}
