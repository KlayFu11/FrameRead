package com.example.server.service.source;

public record SourceIdentity(String sourceType, String canonicalUrl, String platform, String videoId,
                             Integer part, String memberId, String title, Double durationSeconds,
                             String inputDisplay, boolean inputRedacted) { }
