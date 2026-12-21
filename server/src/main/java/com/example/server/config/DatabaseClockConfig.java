package com.example.server.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.time.ZoneId;

@Configuration(proxyBeanMethods = false)
public class DatabaseClockConfig {
    public static final Clock DEFAULT_CLOCK = Clock.system(ZoneId.of("Asia/Shanghai"));

    @Bean
    Clock databaseClock(@Value("${frameread.db.timezone:Asia/Shanghai}") String timezone) {
        if (timezone == null || timezone.isBlank()) return DEFAULT_CLOCK;
        return Clock.system(ZoneId.of(timezone.trim()));
    }
}
