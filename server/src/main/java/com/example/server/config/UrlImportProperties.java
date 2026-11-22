package com.example.server.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "frameread.url-import")
public class UrlImportProperties {
    private long totalMs = 2_700_000;
    private long sourceMs = 1_800_000;
    private long objectMs = 600_000;
    private long publicationMs = 10_000;
    private long maxVideoBytes = 2_147_483_648L;
    private int hostSlots = 2;
    private String hostId = System.getenv().getOrDefault("COMPUTERNAME", System.getenv().getOrDefault("HOSTNAME", "local"));
    private String directory = "runtime/url-imports";
    private int maxAttempts = 5;
    private long retryBaseMs = 1000;
    private long cleanupClaimMs = 60_000;
    private int scanBatch = 20;

    public void validate() {
        if (totalMs <= 0 || sourceMs <= 0 || objectMs <= 0 || publicationMs < 1000 ||
                maxVideoBytes <= 0 || hostSlots <= 0 || hostSlots > 2 || hostId == null ||
                hostId.isBlank() || hostId.length() > 128 || directory == null || directory.isBlank() ||
                maxAttempts < 1 || maxAttempts > 5 || retryBaseMs < 1 || cleanupClaimMs < 1000 || scanBatch < 1) {
            throw new IllegalArgumentException("Invalid frameread.url-import budgets or host identity");
        }
    }
}
