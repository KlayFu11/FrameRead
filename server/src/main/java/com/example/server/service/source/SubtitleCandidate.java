package com.example.server.service.source;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.net.URI;

public record SubtitleCandidate(String id, String language, String type, String format,
                                @JsonIgnore String privateUrl) {
    public SubtitleCandidate {
        type = type == null ? "UNKNOWN" : type.toUpperCase(java.util.Locale.ROOT);
        if (!java.util.Set.of("MANUAL", "AUTO", "UNKNOWN").contains(type)) type = "UNKNOWN";
    }

    public SubtitleCandidate(String id, String language, String type, String format, URI fetchUri) {
        this(id, language, type, format, fetchUri == null ? null : fetchUri.toString());
    }

    @Override
    public String toString() {
        return "SubtitleCandidate[id=" + id + ", language=" + language + ", type=" + type + ", format=" + format + "]";
    }
}
