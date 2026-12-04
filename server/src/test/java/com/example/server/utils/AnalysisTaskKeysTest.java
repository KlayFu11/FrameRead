package com.example.server.utils;

import com.example.server.dto.AnalysisMode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class AnalysisTaskKeysTest {
    @Test
    void separatesLiteralModePrefixInAGeneralGoalFromTheActualMode() {
        String general = AnalysisTaskKeys.goalDigest("REVIEW\u241Fgoal", AnalysisMode.GENERAL);
        String review = AnalysisTaskKeys.goalDigest("goal", AnalysisMode.REVIEW);

        assertNotEquals(general, review);
        assertEquals("v2:REVIEW:0304523efff53f243d76dc81b7c271f922292543cead846ee714f066c3331e5f", review);
        assertEquals(review, AnalysisTaskKeys.goalDigest("  goal\t", AnalysisMode.REVIEW));
    }
}
