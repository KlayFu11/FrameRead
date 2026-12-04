package com.example.server.utils;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.support.PropertySourcesPlaceholderConfigurer;
import org.springframework.core.io.support.ResourcePropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;

class EmbeddingConfigurationTest {
    private final ApplicationContextRunner contexts = new ApplicationContextRunner()
            .withInitializer(context -> {
                // 配置缺项测试与宿主的真实凭据隔离，所有有效输入均由用例显式提供。
                context.getEnvironment().getPropertySources()
                        .remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
                try {
                    context.getEnvironment().getPropertySources()
                            .addLast(new ResourcePropertySource("classpath:application.properties"));
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            }).withUserConfiguration(EmbeddingUtils.class, Placeholders.class);

    @Test
    void arkDoesNotUseALegacyKeyWhenItsDedicatedKeyIsMissing() {
        contexts.withPropertyValues("EMBEDDING_PROTOCOL=ark-multimodal",
                "EMBEDDING_BASE_URL=https://ark.cn-beijing.volces.com/api/v3",
                "SILICONFLOW_API_KEY=legacy-fixture").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseMessage(
                    "Ark Embedding requires its own API key and base URL");
        });
    }

    @Test
    void arkDoesNotUseALegacyUrlWhenItsDedicatedUrlIsMissing() {
        contexts.withPropertyValues("EMBEDDING_PROTOCOL=ark-multimodal",
                "EMBEDDING_API_KEY=ark-fixture", "SILICONFLOW_BASE_URL=http://localhost:1")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasRootCauseMessage(
                            "Ark Embedding requires its own API key and base URL");
                });
    }

    @Test
    void defaultOpenaiStillUsesLegacyConfigurationButAnExplicitEmptyKeyDisablesIt() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new AtomicInteger();
        server.createContext("/v1/embeddings", exchange -> {
            requests.incrementAndGet();
            assertEquals("Bearer legacy-fixture", exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = "{\"data\":[{\"embedding\":[0.25,0.75]}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
            exchange.close();
        });
        server.start();
        try {
            var configured = contexts.withPropertyValues("SILICONFLOW_API_KEY=legacy-fixture",
                    "SILICONFLOW_BASE_URL=http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            configured.run(context -> {
                assertThat(context).hasNotFailed();
                assertEquals(List.of(0.25, 0.75), context.getBean(EmbeddingUtils.class).embed("public test"));
            });
            configured.withPropertyValues("EMBEDDING_API_KEY=").run(context -> {
                assertThat(context).hasNotFailed();
                assertThrows(IllegalStateException.class,
                        () -> context.getBean(EmbeddingUtils.class).embed("public test"));
            });
            assertEquals(1, requests.get());
        } finally {
            server.stop(0);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class Placeholders {
        @Bean
        static PropertySourcesPlaceholderConfigurer placeholders() {
            return new PropertySourcesPlaceholderConfigurer();
        }
    }
}
