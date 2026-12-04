package com.example.server.dto;

public record TranscriptSegment(long startMs, long endMs, String text, String precision, String status) {

    public TranscriptSegment(long startMs, long endMs, String text) {
        this(startMs, endMs, text, "FRAGMENT", text == null || text.isBlank() ? "EMPTY" : "VALID");
    }

    public TranscriptSegment {
        if (startMs < 0 || endMs <= startMs) throw new IllegalArgumentException("invalid transcript range");
        text = text == null ? "" : text;
        precision = precision == null ? "FRAGMENT" : precision;
        status = status == null ? (text.isBlank() ? "EMPTY" : "VALID") : status;
    }
}
