package com.example.server.service;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Carries the current Agent deadline through the synchronous orchestration thread.
 * Model calls use the remaining time as their own timeout, so a slow provider cannot
 * silently run past the task budget.
 */
public final class AgentExecutionBudget {

    private static final ThreadLocal<BudgetState> CURRENT = new ThreadLocal<>();

    private AgentExecutionBudget() {
    }

    public static Scope open(long maxDurationMs) {
        return open(maxDurationMs, Long.MAX_VALUE, Long.MAX_VALUE, Double.POSITIVE_INFINITY,
                null);
    }

    /** 打开一个有独立期限但共享累计消耗的阶段预算。 */
    public static Scope open(long maxDurationMs, long maxCalls, long maxTokens,
                             double maxCost, BudgetListener listener) {
        if (maxDurationMs < 1) throw new IllegalArgumentException("Agent 执行时长预算必须大于 0");
        if (maxCalls < 1 || maxTokens < 1 || maxCost < 0 || Double.isNaN(maxCost)) {
            throw new IllegalArgumentException("Agent 调用预算必须为正数");
        }
        BudgetState previous = CURRENT.get();
        long requested = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxDurationMs);
        BudgetState current = previous == null
                ? new BudgetState(requested, maxCalls, maxTokens, normalizeCost(maxCost),
                new UsageAccount(), listener == null ? BudgetListener.NOOP : listener)
                : previous.child(Math.min(previous.deadlineNanos, requested), maxCalls, maxTokens,
                normalizeCost(maxCost), listener == null ? previous.listener : listener);
        CURRENT.set(current);
        AtomicBoolean closed = new AtomicBoolean();
        return () -> {
            if (closed.compareAndSet(false, true)) {
                if (previous == null) CURRENT.remove();
                else CURRENT.set(previous);
            }
        };
    }

    public static long remainingMillis() {
        BudgetState state = CURRENT.get();
        if (state == null) return Long.MAX_VALUE;
        long remainingNanos = state.deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0) throw new DeadlineExceededException("Agent 已耗尽执行时长预算");
        return Math.max(1, TimeUnit.NANOSECONDS.toMillis(remainingNanos));
    }

    public static void check(String stage) {
        try {
            remainingMillis();
        } catch (DeadlineExceededException e) {
            throw new DeadlineExceededException(stage + " 后终止：" + e.getMessage());
        }
    }

    public static void recordCall(String category) {
        BudgetState state = CURRENT.get();
        if (state == null) return;
        long calls = ++state.account.calls;
        state.listener.onCall(category == null ? "unknown" : category);
        if (calls > state.maxCalls) {
            throw new BudgetExceededException("Agent 已超过调用次数预算");
        }
    }

    public static void recordUsage(String category, long estimatedTokens,
                                   double estimatedCost, boolean known) {
        if (estimatedTokens < 0 || estimatedCost < 0 || !Double.isFinite(estimatedCost)) {
            throw new IllegalArgumentException("Agent 用量必须为有限非负数");
        }
        BudgetState state = CURRENT.get();
        if (state == null) return;
        state.account.tokens += estimatedTokens;
        state.account.cost += estimatedCost;
        if (!known) state.account.unknownUsages++;
        state.listener.onUsage(category == null ? "unknown" : category,
                estimatedTokens, estimatedCost, known);
        if (state.account.tokens > state.maxTokens || state.account.cost > state.maxCost
                || (!known && state.maxCost < Double.POSITIVE_INFINITY)) {
            throw new BudgetExceededException(!known && state.maxCost < Double.POSITIVE_INFINITY
                    ? "Agent 用量成本未知，无法在硬成本预算下继续"
                    : "Agent 已超过 Token 或成本预算");
        }
    }

    /** 供应商已被调用但回执无法确认时，持久化未知状态而不是伪造零用量。 */
    public static void recordUnknown(String category) {
        recordUsage(category, 0, 0, false);
    }

    public static Usage usage() {
        BudgetState state = CURRENT.get();
        if (state == null) return new Usage(0, 0, 0, 0);
        return new Usage(state.account.calls, state.account.tokens, state.account.cost,
                state.account.unknownUsages);
    }

    private static double normalizeCost(double maxCost) {
        return maxCost == 0 ? Double.POSITIVE_INFINITY : maxCost;
    }

    @FunctionalInterface
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    public interface BudgetListener {
        BudgetListener NOOP = new BudgetListener() { };

        default void onCall(String category) { }

        default void onUsage(String category, long estimatedTokens, double estimatedCost,
                             boolean known) { }
    }

    public record Usage(long calls, long estimatedTokens, double estimatedCost,
                        long unknownUsages) { }

    public static class DeadlineExceededException extends IllegalStateException {
        public DeadlineExceededException(String message) {
            super(message);
        }
    }

    public static class BudgetExceededException extends DeadlineExceededException {
        public BudgetExceededException(String message) {
            super(message);
        }
    }

    private static final class UsageAccount {
        private long calls;
        private long tokens;
        private double cost;
        private long unknownUsages;
    }

    private static final class BudgetState {
        private final long deadlineNanos;
        private final long maxCalls;
        private final long maxTokens;
        private final double maxCost;
        private final UsageAccount account;
        private final BudgetListener listener;

        private BudgetState(long deadlineNanos, long maxCalls, long maxTokens, double maxCost,
                            UsageAccount account, BudgetListener listener) {
            this.deadlineNanos = deadlineNanos;
            this.maxCalls = maxCalls;
            this.maxTokens = maxTokens;
            this.maxCost = maxCost;
            this.account = account;
            this.listener = listener;
        }

        private BudgetState child(long deadlineNanos, long maxCalls, long maxTokens,
                                  double maxCost, BudgetListener listener) {
            return new BudgetState(deadlineNanos, Math.min(this.maxCalls, maxCalls),
                    Math.min(this.maxTokens, maxTokens), Math.min(this.maxCost, maxCost),
                    account, listener);
        }
    }
}
