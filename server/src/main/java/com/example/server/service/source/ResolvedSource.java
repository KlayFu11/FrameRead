package com.example.server.service.source;

import java.time.Instant;

public record ResolvedSource(SourceIdentity identity, String downloadUrl, String downloadId,
                             Instant sourceDeadline) { }
