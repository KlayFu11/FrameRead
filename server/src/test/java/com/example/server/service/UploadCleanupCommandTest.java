package com.example.server.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class UploadCleanupCommandTest {
    private static final String ID = "2af57093-53a5-4b50-9de8-686e51248b6b";

    @Test void defaultBudgetRemainsFive() {
        assertEquals(5, UploadCleanupCommand.configuration(new String[]{ID}).getMaxAttempts());
    }

    @Test void lowerDeploymentBudgetIsPassedToRetrySelection() {
        assertEquals(3, UploadCleanupCommand.configuration(new String[]{ID, "3"}).getMaxAttempts());
    }

    @Test void invalidBudgetAndIdentityFailBeforeDatabaseAccess() {
        for (String budget : new String[]{"0", "6", "invalid"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> UploadCleanupCommand.configuration(new String[]{ID, budget}));
        }
        assertThrows(IllegalArgumentException.class,
                () -> UploadCleanupCommand.configuration(new String[]{"invalid", "3"}));
        assertThrows(IllegalArgumentException.class,
                () -> UploadCleanupCommand.configuration(new String[]{}));
    }
}
