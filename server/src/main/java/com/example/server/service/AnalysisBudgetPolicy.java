package com.example.server.service;

/** 在分析受理时保存的累计预算与各阶段时限。 */
public record AnalysisBudgetPolicy(int version, long maxCalls, long maxTokens, double maxCost,
                                   long preparationMs, long agentDurationMs, int maxRounds) {
    public AnalysisBudgetPolicy {
        if (version != 1 || maxCalls < 1 || maxTokens < 1 || !Double.isFinite(maxCost) || maxCost < 0
                || preparationMs < 1 || agentDurationMs < 1 || maxRounds < 1) {
            throw new IllegalArgumentException("分析预算配置无效");
        }
    }
}
