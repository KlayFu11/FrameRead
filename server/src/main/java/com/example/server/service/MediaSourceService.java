package com.example.server.service;

import com.example.server.dto.MediaSourceSummary;
import com.example.server.entity.MediaFile;
import com.example.server.service.source.SourceIdentity;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Service;

@Service
public class MediaSourceService {
    private final MediaService media;
    private final ObjectMapper json;
    public MediaSourceService(MediaService media, ObjectMapper json) { this.media = media; this.json = json; }

    public MediaSourceSummary read(Long id, Long userId) {
        MediaFile row = media.requireOwnedMedia(id, userId);
        String type = row.getSourceType() == null ? "LEGACY_UNKNOWN" : row.getSourceType();
        SourceIdentity source = decode(row);
        JsonNode adoption = adoption(row);
        boolean fixed = adoption != null;
        return new MediaSourceSummary(id, type, source == null ? null : source.inputDisplay(),
                source != null && source.inputRedacted(), source == null ? null : source.canonicalUrl(),
                source == null ? null : source.platform(), source == null ? null : source.videoId(),
                source == null ? null : source.part(), source == null ? null : source.memberId(),
                source == null ? null : source.title(), source == null ? null : source.durationSeconds(),
                fixed ? "FIXED" : "LEGACY_UNKNOWN".equals(type) ? "LEGACY_UNKNOWN" : "UNFIXED",
                field(adoption, "kind"), field(adoption, "language"), field(adoption, "subtitleType"), field(adoption, "precision"),
                fixed ? field(adoption, "diagnostic") : "LEGACY_UNKNOWN".equals(type) ? "历史来源未经确认" : "文本材料尚未固定");
    }

    private JsonNode adoption(MediaFile row) {
        if (row.getFixedMaterialsFingerprint() == null) return null;
        String payload = row.getFixedMaterialsAdoption();
        if (payload == null || payload.length() > 16_384) throw new IllegalStateException("固定采用信息不可读");
        try {
            JsonNode value = json.readTree(payload);
            if (!value.isObject()) throw new IllegalStateException("固定采用信息不可读");
            return value;
        } catch (JsonProcessingException error) { throw new IllegalStateException("固定采用信息不可读", error); }
    }

    private String field(JsonNode adoption, String name) {
        if (adoption == null || !adoption.hasNonNull(name)) return null;
        String value = adoption.get(name).asText();
        if (value.length() > 128) throw new IllegalStateException("固定采用字段超限");
        return value;
    }

    private SourceIdentity decode(MediaFile row) {
        if (row.getSourceIdentity() == null) return null;
        if (row.getSourceIdentity().length() > 16_384) throw new IllegalStateException("Persisted source exceeds size limit");
        try { return json.readValue(row.getSourceIdentity(), SourceIdentity.class); }
        catch (JsonProcessingException error) { throw new IllegalStateException("Persisted source cannot be read", error); }
    }
}
