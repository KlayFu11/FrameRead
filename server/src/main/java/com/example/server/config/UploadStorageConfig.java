package com.example.server.config;

import io.minio.MinioClient;
import okhttp3.OkHttpClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

@Configuration
public class UploadStorageConfig {
    @Bean
    public MinioClient uploadChunkMinioClient(
            @Value("${minio.endpoint}") String endpoint,
            @Value("${minio.accessKey}") String accessKey,
            @Value("${minio.secretKey}") String secretKey,
            @Value("${frameread.upload.chunk-io-timeout-ms:120000}") long timeoutMillis) {
        return client(endpoint, accessKey, secretKey, timeoutMillis);
    }

    @Bean
    public MinioClient uploadMergeMinioClient(
            @Value("${minio.endpoint}") String endpoint,
            @Value("${minio.accessKey}") String accessKey,
            @Value("${minio.secretKey}") String secretKey,
            @Value("${frameread.upload.merge-io-timeout-ms:600000}") long timeoutMillis) {
        return client(endpoint, accessKey, secretKey, timeoutMillis);
    }

    private MinioClient client(String endpoint, String accessKey, String secretKey, long timeoutMillis) {
        if (timeoutMillis <= 0 || timeoutMillis > Duration.ofHours(24).toMillis()) {
            throw new IllegalArgumentException("upload storage timeout must be within (0, 24h]");
        }
        return MinioClient.builder().endpoint(endpoint).credentials(accessKey, secretKey)
                .httpClient(new OkHttpClient.Builder().callTimeout(Duration.ofMillis(timeoutMillis)).build())
                .build();
    }
}
