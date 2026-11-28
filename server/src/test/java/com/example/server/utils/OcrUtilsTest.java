package com.example.server.utils;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class OcrUtilsTest {
    @TempDir
    Path tempDir;

    @Test
    void returnsOnlyRecognizedTextWhenTheToolWritesDiagnostics() throws Exception {
        assertEquals("recognized frame text", recognizeFixture(true));
    }

    @Test
    void reportsEmptyTextWhenTheToolOnlyWritesDiagnostics() throws Exception {
        assertEquals("", recognizeFixture(false));
    }

    private String recognizeFixture(boolean emitsText) throws Exception {
        Path fixture = Files.writeString(tempDir.resolve("OcrFixture.java"), """
                class OcrFixture {
                    public static void main(String[] args) {
                        System.err.println("Estimating resolution as 159");
                        if (%s) System.out.println("recognized frame text");
                    }
                }
                """.formatted(emitsText));
        String java = ProcessHandle.current().info().command().orElseThrow();
        return new OcrUtils(java).recognize(fixture.toFile());
    }
}
