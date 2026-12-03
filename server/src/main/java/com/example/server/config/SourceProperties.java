package com.example.server.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

@Data
@Component
@ConfigurationProperties(prefix = "frameread.source")
public class SourceProperties {
    private String runtimeImage = "";
    private String dockerExecutable = "docker";
    private String taskVolume = "";
    private String taskVolumeMount = "";
    private String bilibiliCookieFile = "";
    private List<String> deniedNetworks = new ArrayList<>();
    private List<String> dnsServers = new ArrayList<>(List.of("1.1.1.1", "1.0.0.1"));
    private long sourceMs = 1_800_000;
    private long resolutionMs = 60_000;
    private long httpMs = 30_000;
    private long finalMaxBytes = 2_147_483_648L;
    private long taskMaxBytes = 6_442_450_944L;
    private int metadataMaxBytes = 1_048_576;
    private int subtitleMaxBytes = 16_777_216;
    private int logMaxBytes = 1_048_576;
    private int httpAttempts = 3;
    private int maxRedirects = 5;

    public void validate() {
        if (sourceMs <= 0 || sourceMs > 1_800_000 || resolutionMs <= 0 || resolutionMs > 60_000 ||
                httpMs <= 0 || httpMs > 30_000 || finalMaxBytes <= 0 || finalMaxBytes > 2_147_483_648L ||
                taskMaxBytes > 6_442_450_944L ||
                taskMaxBytes <= finalMaxBytes * 2 + 16_777_216L || metadataMaxBytes <= 0 ||
                metadataMaxBytes > 1_048_576 || subtitleMaxBytes <= 0 || subtitleMaxBytes > 16_777_216 ||
                logMaxBytes <= 0 || logMaxBytes > 1_048_576 ||
                httpAttempts < 1 || httpAttempts > 3 || maxRedirects < 0 || maxRedirects > 10 ||
                dockerExecutable == null || dockerExecutable.isBlank() || deniedNetworks == null || dnsServers == null || dnsServers.isEmpty()) {
            throw new IllegalArgumentException("Invalid frameread.source deadlines, limits or runtime");
        }
        boolean hasVolume = taskVolume != null && !taskVolume.isBlank();
        boolean hasMount = taskVolumeMount != null && !taskVolumeMount.isBlank();
        if (hasVolume != hasMount || (hasVolume && !taskVolume.trim().matches("[A-Za-z0-9][A-Za-z0-9_.-]*"))) {
            throw new IllegalArgumentException("Invalid frameread.source task volume mapping");
        }
    }
}
