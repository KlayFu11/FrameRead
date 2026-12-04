package com.example.server.service;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AgentExecutionBudgetTest {

    @Test
    void rejectsWorkAfterDeadline() throws Exception {
        try (AgentExecutionBudget.Scope ignored = AgentExecutionBudget.open(1)) {
            Thread.sleep(5);
            assertThrows(
                    AgentExecutionBudget.DeadlineExceededException.class,
                    AgentExecutionBudget::remainingMillis);
        }
        assertDoesNotThrow(AgentExecutionBudget::remainingMillis);
    }

    @Test
    void nestedScopesShareAccountingAndDoNotResetLimits() {
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger usages = new AtomicInteger();
        try (AgentExecutionBudget.Scope ignored = AgentExecutionBudget.open(10_000, 2, 5, 1,
                new AgentExecutionBudget.BudgetListener() {
                    @Override
                    public void onCall(String category) {
                        calls.incrementAndGet();
                    }

                    @Override
                    public void onUsage(String category, long estimatedTokens,
                                         double estimatedCost, boolean known) {
                        usages.incrementAndGet();
                    }
                })) {
            AgentExecutionBudget.recordCall("preparation");
            try (AgentExecutionBudget.Scope ignoredInner = AgentExecutionBudget.open(1_000)) {
                AgentExecutionBudget.recordCall("query");
                AgentExecutionBudget.recordUsage("query", 5, 0, true);
                assertEquals(2, AgentExecutionBudget.usage().calls());
                assertEquals(5, AgentExecutionBudget.usage().estimatedTokens());
            }

            assertThrows(AgentExecutionBudget.BudgetExceededException.class,
                    () -> AgentExecutionBudget.recordCall("agent"));
            assertEquals(3, AgentExecutionBudget.usage().calls(),
                    "被拒绝的尝试也要留下调用记账");
            assertEquals(3, calls.get(), "持久账本要记录被预算拒绝的调用尝试");
            assertEquals(2, usages.get(), "预算拒绝发生在外发前，按已知零用量结算");
        }
        assertEquals(0, AgentExecutionBudget.usage().calls());
    }

    @Test
    void unknownUsageIsRecordedWithoutPretendingItWasZero() {
        try (AgentExecutionBudget.Scope ignored = AgentExecutionBudget.open(10_000, 2, 5, 0,
                null)) {
            AgentExecutionBudget.recordUsage("model", 0, 0, false);
            AgentExecutionBudget.Usage usage = AgentExecutionBudget.usage();
            assertEquals(1, usage.unknownUsages());
        }
    }

    @Test
    void eachCallIdentitySettlesWithItsOwnOutcome() {
        java.util.List<String> outcomes = new java.util.ArrayList<>();
        java.util.List<Long> settledTokens = new java.util.ArrayList<>();
        try (AgentExecutionBudget.Scope ignored = AgentExecutionBudget.open(10_000, 10, 100, 0,
                new AgentExecutionBudget.BudgetListener() {
                    @Override
                    public String onCallRegistered(String category) {
                        return "call-" + outcomes.size() + "-" + category;
                    }

                    @Override
                    public void onCallSettled(String callId, String outcome, long tokens,
                                              double cost, String diagnostic) {
                        outcomes.add(callId + ":" + outcome + ":" + diagnostic);
                        settledTokens.add(tokens);
                    }
                })) {
            AgentExecutionBudget.recordCall("model");
            AgentExecutionBudget.recordUsage("model", 7, 0, true);
            AgentExecutionBudget.recordCall("model");
            AgentExecutionBudget.recordUnknown("model");
            AgentExecutionBudget.recordCall("model");
            AgentExecutionBudget.recordNotSent("model");
        }

        assertEquals(java.util.List.of(
                "call-0-model:SETTLED:null",
                "call-1-model:UNKNOWN:UNKNOWN_USAGE",
                "call-2-model:NOT_SENT:NOT_SENT"), outcomes);
        assertEquals(java.util.List.of(7L, 0L, 0L), settledTokens);
    }

    @Test
    void unknownUsageCannotBypassFiniteCostCap() {
        try (AgentExecutionBudget.Scope ignored = AgentExecutionBudget.open(10_000, 2, 5, 1,
                null)) {
            assertThrows(AgentExecutionBudget.BudgetExceededException.class,
                    () -> AgentExecutionBudget.recordUnknown("model"));
            assertEquals(1, AgentExecutionBudget.usage().unknownUsages());
        }
    }
}
