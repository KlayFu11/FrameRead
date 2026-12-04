package com.example.server.dto;

public record MediaSourceSummary(Long mediaId, String sourceType, String inputDisplay, boolean inputRedacted,
                                 String canonicalUrl, String platform, String videoId, Integer part,
                                 String memberId, String title, Double durationSeconds, String adoptionState,
                                 String textSourceKind, String language, String subtitleType,
                                 String timePrecision, String diagnostic) { }
