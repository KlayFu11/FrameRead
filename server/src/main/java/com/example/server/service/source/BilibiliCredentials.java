package com.example.server.service.source;

import com.example.server.common.ErrorCode;
import com.example.server.config.SourceProperties;
import com.example.server.exception.SourceException;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

final class BilibiliCredentials {
    private static final int MAXIMUM_BYTES = 16_384;
    private static final String VALUE = "[\\x21\\x23-\\x2B\\x2D-\\x3A\\x3C-\\x5B\\x5D-\\x7E]*";
    private final SourceProperties properties;

    BilibiliCredentials(SourceProperties properties) {
        this.properties = properties;
    }

    String readCookie() {
        String configured = properties.getBilibiliCookieFile();
        if (configured == null || configured.isBlank()) return null;
        try {
            Path path = Path.of(configured);
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw invalid();
            byte[] bytes;
            try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                bytes = input.readNBytes(MAXIMUM_BYTES + 1);
            }
            if (bytes.length == 0 || bytes.length > MAXIMUM_BYTES) throw invalid();
            String cookie = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            if (cookie.endsWith("\r\n")) cookie = cookie.substring(0, cookie.length() - 2);
            else if (cookie.endsWith("\n")) cookie = cookie.substring(0, cookie.length() - 1);
            if (cookie.isEmpty()) throw invalid();
            for (String pair : cookie.split("; *", -1)) {
                if (!pair.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+=(?:" + VALUE + "|\"" + VALUE + "\")")) throw invalid();
            }
            return cookie;
        } catch (IOException | IllegalArgumentException | SecurityException failure) {
            // 本地路径和凭据字节不能进入异常链或上层日志。
            throw invalid();
        }
    }

    private SourceException invalid() {
        return new SourceException(ErrorCode.SERVICE_UNAVAILABLE, "BILIBILI_CREDENTIALS_INVALID", "SUBTITLE", "Bilibili 本地登录态文件不可用");
    }
}
