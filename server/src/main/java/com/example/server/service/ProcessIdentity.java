package com.example.server.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.OptionalLong;

/** Linux 进程身份使用内核启动批次和 starttime tick，避免 JVM wall-clock 重建产生漂移。 */
final class ProcessIdentity {
    private static final Path BOOT_ID = Path.of("/proc/sys/kernel/random/boot_id");

    private ProcessIdentity() { }

    static Optional<LinuxIdentity> forPid(long pid) {
        if (pid <= 0) return Optional.empty();
        Optional<String> bootId = readBootId();
        OptionalLong startTicks = readStartTicks(pid);
        if (bootId.isEmpty() || startTicks.isEmpty()) return Optional.empty();
        return Optional.of(new LinuxIdentity(bootId.get(), startTicks.getAsLong()));
    }

    static boolean matchesOrUnavailable(String expectedBootId, long expectedStartTicks,
                                        Optional<LinuxIdentity> observed) {
        if (expectedBootId == null || expectedBootId.isBlank() || expectedStartTicks <= 0) return true;
        return observed.map(actual -> actual.startTicks() == expectedStartTicks &&
                actual.bootId().equals(expectedBootId)).orElse(true);
    }

    static Optional<String> readBootId() {
        try {
            String value = Files.readString(BOOT_ID, StandardCharsets.US_ASCII).strip();
            if (value.isEmpty() || value.length() > 128 || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0)
                return Optional.empty();
            return Optional.of(value);
        } catch (IOException | SecurityException failure) {
            return Optional.empty();
        }
    }

    static OptionalLong readStartTicks(long pid) {
        if (pid <= 0) return OptionalLong.empty();
        try {
            return parseStartTicks(Files.readString(
                    Path.of("/proc", Long.toString(pid), "stat"), StandardCharsets.US_ASCII));
        } catch (IOException | SecurityException failure) {
            return OptionalLong.empty();
        }
    }

    static OptionalLong parseStartTicks(String stat) {
        if (stat == null) return OptionalLong.empty();
        // comm 可以包含空格和 ')'; 最后的 ") " 才是 state 字段前的分隔符。
        int commandEnd = stat.lastIndexOf(") ");
        if (commandEnd < 0 || commandEnd + 2 >= stat.length()) return OptionalLong.empty();
        String[] fields = stat.substring(commandEnd + 2).strip().split("\\s+");
        // 后缀从 field 3 开始；Linux starttime 是 field 22，因此索引为 19。
        if (fields.length <= 19 || !fields[19].matches("[1-9][0-9]*")) return OptionalLong.empty();
        try {
            return OptionalLong.of(Long.parseLong(fields[19]));
        } catch (NumberFormatException failure) {
            return OptionalLong.empty();
        }
    }

    record LinuxIdentity(String bootId, long startTicks) { }
}
