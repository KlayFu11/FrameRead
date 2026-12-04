package com.example.server.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class AnalysisBudgetSettings {
    private final AnalysisBudgetPolicy current;

    public AnalysisBudgetSettings(@Value("${frameread.retrieval.max-calls:128}") long maxCalls,
                                  @Value("${agent.budget.max-estimated-tokens:50000}") long maxTokens,
                                  @Value("${agent.budget.max-estimated-cost:0}") double maxCost,
                                  @Value("${frameread.retrieval.preparation-ms:600000}") long preparationMs,
                                  @Value("${agent.budget.max-duration-ms:120000}") long agentDurationMs,
                                  @Value("${agent.budget.max-rounds:2}") int maxRounds) {
        current = new AnalysisBudgetPolicy(1, maxCalls, maxTokens, maxCost, preparationMs, agentDurationMs, maxRounds);
    }

    public AnalysisBudgetPolicy current() {
        return current;
    }
}
