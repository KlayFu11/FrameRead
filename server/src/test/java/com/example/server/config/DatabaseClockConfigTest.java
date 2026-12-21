package com.example.server.config;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.*;

class DatabaseClockConfigTest {
    private final DatabaseClockConfig config = new DatabaseClockConfig();

    @Test
    void missingPropertyUsesShanghai() {
        try (var context = new AnnotationConfigApplicationContext(DatabaseClockConfig.class)) {
            assertEquals(ZoneId.of("Asia/Shanghai"), context.getBean(Clock.class).getZone());
        }
    }

    @Test
    void emptySettingsUseDefaultClock() {
        assertSame(DatabaseClockConfig.DEFAULT_CLOCK, config.databaseClock(null));
        assertSame(DatabaseClockConfig.DEFAULT_CLOCK, config.databaseClock(""));
        assertSame(DatabaseClockConfig.DEFAULT_CLOCK, config.databaseClock("  \t"));
    }

    @Test
    void trimsExplicitZoneAndRejectsUnknownZone() {
        assertEquals(ZoneId.of("UTC"), config.databaseClock(" UTC ").getZone());
        assertThrows(DateTimeException.class, () -> config.databaseClock("invalid/zone"));
    }
}
