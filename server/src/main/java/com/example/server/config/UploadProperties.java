package com.example.server.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "frameread.upload")
public class UploadProperties {
    private long idleMs = 86_400_000;
    private long leaseMs = 120_000;
    private long heartbeatMs = 15_000;
    private long chunkOperationMs = 300_000;
    private long mergeOperationMs = 3_600_000;
    private int maxWriters = 6;
    private int maxAttempts = 5;
    private long retryBaseMs = 1000;
    private int scanBatch = 20;
    private int resourceBatch = 20;
    private String tempDirectory = "runtime/upload-temp";

    public void validate() {
        if (idleMs <= 0 || leaseMs <= 0 || heartbeatMs <= 0 || heartbeatMs >= leaseMs ||
                chunkOperationMs <= 0 || mergeOperationMs <= 0 || maxWriters <= 0 ||
                maxAttempts <= 0 || maxAttempts > 5 || retryBaseMs <= 0 || scanBatch <= 0 || resourceBatch <= 0) {
            throw new IllegalArgumentException("Invalid frameread.upload deadlines, limits or cleanup budget");
        }
    }
}
