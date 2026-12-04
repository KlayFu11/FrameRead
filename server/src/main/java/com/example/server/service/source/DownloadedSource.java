package com.example.server.service.source;

import java.nio.file.Path;

public record DownloadedSource(SourceIdentity identity, Path file) { }
