package com.example.server.service.source;

import com.example.server.config.SourceProperties;
import com.example.server.exception.SourceException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BilibiliCredentialsTest {
    @TempDir Path directory;

    @Test
    void unconfiguredCredentialsRemainAnonymous() {
        assertNull(new BilibiliCredentials(new SourceProperties()).readCookie());
    }

    @Test
    void acceptsCookiePairsAndOptionalFinalLineEndingWithoutPublishingTheValue() throws Exception {
        String cookie = "SESSDATA=synthetic-only; bili_jct=abc123; empty=; quoted=\"abc\"";
        Path file = directory.resolve("cookie.txt");
        Files.writeString(file, cookie + "\r\n", StandardCharsets.UTF_8);
        var properties = new SourceProperties();
        properties.setBilibiliCookieFile(file.toString());
        var credentials = new BilibiliCredentials(properties);
        assertEquals(cookie, credentials.readCookie());
        assertFalse(credentials.toString().contains("synthetic-only"));
        var json = new ObjectMapper().disable(com.fasterxml.jackson.databind.SerializationFeature.FAIL_ON_EMPTY_BEANS);
        assertFalse(json.writeValueAsString(credentials).contains("synthetic-only"));
    }

    @Test
    void rejectsMalformedOrOversizedCredentialsWithoutLeakingContentsOrCauses() throws Exception {
        Path file = directory.resolve("cookie.txt");
        var properties = new SourceProperties();
        properties.setBilibiliCookieFile(file.toString());
        for (String bad : List.of("", "Cookie: SESSDATA=synthetic-only", "SESSDATA=synthetic-only\nother=x",
                "SESSDATA=synthetic-only\rX-Test=yes", "SESSDATA=bad value", "SESSDATA=中文", "broken",
                "SESSDATA=\"unclosed", "SESSDATA=x;", "SESSDATA=" + "x".repeat(16_384))) {
            Files.writeString(file, bad, StandardCharsets.UTF_8);
            SourceException failure = assertThrows(SourceException.class, () -> new BilibiliCredentials(properties).readCookie());
            assertEquals("BILIBILI_CREDENTIALS_INVALID", failure.reason());
            assertFalse(failure.toString().contains("synthetic-only"));
            assertFalse(failure.toString().contains(file.toString()));
            assertNull(failure.getCause());
        }
        Files.write(file, new byte[]{(byte) 0xc3, (byte) 0x28});
        assertThrows(SourceException.class, () -> new BilibiliCredentials(properties).readCookie());
    }

    @Test
    void missingFileAndDirectoryFailClosedWithoutExposingTheLocalPath() {
        var properties = new SourceProperties();
        for (Path path : List.of(directory.resolve("missing"), directory)) {
            properties.setBilibiliCookieFile(path.toString());
            SourceException failure = assertThrows(SourceException.class, () -> new BilibiliCredentials(properties).readCookie());
            assertEquals("BILIBILI_CREDENTIALS_INVALID", failure.reason());
            assertNull(failure.getCause());
            assertFalse(failure.toString().contains(path.toString()));
        }
    }
}
