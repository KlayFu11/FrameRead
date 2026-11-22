package com.example.server.service.source;

import java.net.URI;
import java.time.Instant;

public interface SourceHttp {
    Reply get(URI uri, Instant deadline);
    record Reply(URI finalUri, int status, byte[] body) { }
}
