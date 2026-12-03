package com.example.server.utils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/** 解析可执行的 ffmpeg 路径：配置了 tool.ffmpeg.dir 时优先使用该目录，未配置则回退 PATH 中的 ffmpeg。 */
public final class FfmpegExecutable {

    private FfmpegExecutable() { }

    public static String resolve(String ffmpegDir) {
        if (ffmpegDir == null || ffmpegDir.isBlank()) {
            return "ffmpeg";
        }
        Path dir = Path.of(ffmpegDir.trim());
        if (Files.isRegularFile(dir)) {
            return dir.toString();
        }
        boolean windows = System.getProperty("os.name", "")
                .toLowerCase(Locale.ROOT).contains("win");
        Path candidate = dir.resolve(windows ? "ffmpeg.exe" : "ffmpeg");
        if (Files.isRegularFile(candidate)) {
            return candidate.toString();
        }
        Path fallback = dir.resolve("ffmpeg");
        return Files.isRegularFile(fallback) ? fallback.toString() : candidate.toString();
    }
}
