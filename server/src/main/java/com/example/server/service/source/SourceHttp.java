package com.example.server.service.source;

import java.net.URI;
import java.time.Instant;

public interface SourceHttp {
    Reply get(URI uri, Instant deadline);
    default Reply getBilibiliPlayer(URI uri, Instant deadline) {
        return get(uri, deadline);
    }
    default Reply get(URI uri, Instant deadline, int maximumBytes) {
        return get(uri, deadline);
    }
    record Reply(URI finalUri, int status, byte[] body) { }
}
