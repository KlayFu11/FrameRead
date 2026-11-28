package com.example.server.service;

import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProcessIdentityTest {
    @Test
    void parsesStartTicksAfterACommandNameContainingClosingParentheses() {
        StringBuilder stat = new StringBuilder("42 (worker) parser) S");
        for (int field = 4; field <= 21; field++) stat.append(' ').append(field);
        stat.append(" 123456");

        OptionalLong startTicks = ProcessIdentity.parseStartTicks(stat.toString());

        assertTrue(startTicks.isPresent());
        assertEquals(123456L, startTicks.getAsLong());
    }

    @Test
    void rejectsMalformedProcStatInsteadOfInventingAnIdentity() {
        assertTrue(ProcessIdentity.parseStartTicks("42 (worker) S 1 2 3").isEmpty());
        assertTrue(ProcessIdentity.parseStartTicks("42 (worker) S 1 2 3 x").isEmpty());
    }

    @Test
    void keepsCleanupBlockedWhenAStableOwnerIdentityCannotBeRead() {
        assertTrue(ProcessIdentity.matchesOrUnavailable("boot", 123L, Optional.empty()));
        assertTrue(ProcessIdentity.matchesOrUnavailable("boot", 123L,
                Optional.of(new ProcessIdentity.LinuxIdentity("boot", 123L))));
        assertFalse(ProcessIdentity.matchesOrUnavailable("boot", 123L,
                Optional.of(new ProcessIdentity.LinuxIdentity("other", 123L))));
        assertTrue(ProcessIdentity.matchesOrUnavailable(null, 123L,
                Optional.of(new ProcessIdentity.LinuxIdentity("other", 123L))));
    }
}
