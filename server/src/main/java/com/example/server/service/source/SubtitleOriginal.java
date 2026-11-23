package com.example.server.service.source;

public record SubtitleOriginal(byte[] bytes, String format) {
    public SubtitleOriginal { bytes = bytes.clone(); }
    @Override public byte[] bytes() { return bytes.clone(); }
    @Override public String toString() { return "SubtitleOriginal[bytes=" + bytes.length + ", format=" + format + "]"; }
}
