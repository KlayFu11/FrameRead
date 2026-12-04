package com.example.server.service;

import com.example.server.dto.FixedMediaMaterials;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.MediaFileMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 跨媒体材料复用的资格判断。
 *
 * <p>Redis 只给出候选媒体；本服务回读 MySQL 核对属主、有效性、来源摘要和已提交材料，
 * 再按文本处理条件与画面完整性决定可独立复用的文本或整份材料。任何候选不可核验时
 * 都按正常处理继续，不把复用失败传播为目标媒体的失败。</p>
 */
@Service
public class FixedMaterialReuseService {
    private static final Logger log = LoggerFactory.getLogger(FixedMaterialReuseService.class);

    private final ReuseCandidateService reuse;
    private final MediaFileMapper media;
    private final FixedMaterialStore materials;
    private final SegmentedTranscriptionService transcription;
    private final ObjectMapper json;

    public FixedMaterialReuseService(ReuseCandidateService reuse, MediaFileMapper media,
                                     FixedMaterialStore materials,
                                     SegmentedTranscriptionService transcription) {
        this(reuse, media, materials, transcription, new ObjectMapper());
    }

    @Autowired
    public FixedMaterialReuseService(ReuseCandidateService reuse, MediaFileMapper media,
                                     FixedMaterialStore materials,
                                     SegmentedTranscriptionService transcription,
                                     ObjectMapper json) {
        this.reuse = reuse;
        this.media = media;
        this.materials = materials;
        this.transcription = transcription;
        this.json = json;
    }

    /** 预查只读取提示与候选事实，不触发外部转写、OCR 或模型调用。 */
    public ReusePlan plan(MediaFile target) {
        if (target == null || target.getId() == null || target.getUserId() == null
                || target.getSourceSha256() == null || target.getSourceSha256().isBlank()) return ReusePlan.none();
        List<Long> candidates = reuse.materialCandidates(target.getUserId(), target.getSourceSha256(), target.getId());
        List<FixedMediaMaterials> sources = new ArrayList<>();
        for (Long candidateId : candidates) {
            if (Thread.currentThread().isInterrupted()) break;
            try {
                MediaFile row = media.selectById(candidateId);
                if (row == null || Boolean.TRUE.equals(row.getDeleted())
                        || !Objects.equals(target.getUserId(), row.getUserId())
                        || !target.getSourceSha256().equals(row.getSourceSha256())
                        || row.getFixedMaterialsFingerprint() == null) continue;
                FixedMediaMaterials source = materials.read(candidateId);
                if (!availableForReuse(target, row, source)) continue;
                sources.add(source);
            } catch (RuntimeException unavailable) {
                log.warn("REUSE_TEXT_UNVERIFIABLE sourceId={}", candidateId, unavailable);
            }
        }
        return new ReusePlan(target.getSourceSha256(), List.copyOf(sources),
                transcription.asrDescriptor());
    }

    /**
     * 本次选源得到有效字幕时优先采用本次字幕；没有可用字幕且候选 ASR 完整、处理条件一致时
     * 才用候选文本，保证不会先跑 ASR 再判断复用。
     */
    public FixedMediaMaterials.TextMaterial textCandidate(ReusePlan plan, FixedMediaMaterials.TextMaterial selected) {
        if (plan == null || !plan.available()) return null;
        if (selected != null && "SUBTITLE".equals(selected.kind())) return null;
        for (FixedMediaMaterials source : plan.sources()) {
            FixedMediaMaterials.TextMaterial text = source.text();
            if (text == null) continue;
            if (reusableWithoutSelection(plan, text)) return text;
        }
        return null;
    }

    /** 整份材料必须与本次实际采用文本等价、画面完整且规则版本一致。 */
    public FixedMediaMaterials wholeCandidate(ReusePlan plan, FixedMediaMaterials.TextMaterial selected) {
        if (plan == null || !plan.available()) return null;
        for (FixedMediaMaterials source : plan.sources()) {
            if (!sameRules(source)) continue;
            FixedMediaMaterials.TextMaterial text = source.text();
            boolean textApplicable;
            if (selected != null && "SUBTITLE".equals(selected.kind())) {
                textApplicable = FixedMaterialReuseIdentity.equivalentText(text, selected);
            } else {
                // 本次没有可用字幕时，已核验的同源字幕或完整 ASR 都可作为采用文本。
                textApplicable = reusableWithoutSelection(plan, text);
            }
            if (!textApplicable || !FixedMaterialReuseIdentity.completeFrames(source.frames())) continue;
            return source;
        }
        return null;
    }

    private boolean availableForReuse(MediaFile target, MediaFile sourceRow, FixedMediaMaterials source) {
        if (source == null || source.fingerprint() == null || source.fingerprint().isBlank()) return false;
        var sourceIdentity = source.inputIdentity();
        var targetIdentity = FixedMaterialReuseIdentity.readInputIdentity(target, json);
        var persistedSourceIdentity = FixedMaterialReuseIdentity.readInputIdentity(sourceRow, json);
        if (!FixedMaterialReuseIdentity.compatibleInputs(sourceIdentity, targetIdentity)
                || !FixedMaterialReuseIdentity.compatibleInputs(sourceIdentity, persistedSourceIdentity)) return false;
        // 文本只依赖已保存的原文、时间与处理条件；规则版本由整份材料复用另行核对。
        return true;
    }

    private boolean sameRules(FixedMediaMaterials source) {
        return VideoContextService.NORMALIZATION_VERSION.equals(source.normalizationVersion())
                && VideoContextService.CONTEXT_VERSION.equals(source.contextVersion());
    }

    private boolean asrCompatible(ReusePlan plan, FixedMediaMaterials.TextMaterial text) {
        return FixedMaterialReuseIdentity.equivalentProcessing(text == null ? null : text.processing(),
                plan.asrDescriptor());
    }

    /** 本次选源无字幕时可采用的事实：已核验字幕原文，或完整且处理条件一致的 ASR。 */
    private boolean reusableWithoutSelection(ReusePlan plan, FixedMediaMaterials.TextMaterial text) {
        if (text == null) return false;
        if ("SUBTITLE".equals(text.kind())) {
            return FixedMaterialReuseIdentity.usableSubtitle(text);
        }
        return FixedMaterialReuseIdentity.completeAsr(text) && asrCompatible(plan, text);
    }

    /** 一次准备过程中固定的候选快照；重投时重新预查，不缓存跨执行的旧事实。 */
    public record ReusePlan(String sourceSha256, List<FixedMediaMaterials> sources,
                            FixedMediaMaterials.TextProcessing asrDescriptor) {
        public ReusePlan {
            sources = sources == null ? List.of() : List.copyOf(sources);
        }

        static ReusePlan none() {
            return new ReusePlan(null, List.of(), null);
        }

        public boolean available() {
            return !sources.isEmpty();
        }

        public boolean hasWholeHint() {
            return sources.stream().anyMatch(source -> FixedMaterialReuseIdentity.completeFrames(source.frames()));
        }
    }
}
