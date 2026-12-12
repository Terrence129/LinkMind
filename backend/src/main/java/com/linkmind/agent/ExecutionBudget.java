package com.linkmind.agent;

import com.linkmind.conversation.ConversationStore.Work;
import com.linkmind.model.ModelClient.Result;
import com.linkmind.model.ModelFailure;

import java.math.BigDecimal;
import java.util.concurrent.TimeUnit;

final class ExecutionBudget {
    final RunFeedback feedback = new RunFeedback();
    private final Work work;
    final long deadline;
    private BigDecimal cost = BigDecimal.ZERO;
    private boolean missingUsage;
    boolean retriedContinuation;

    ExecutionBudget(Work work) {
        this.work = work;
        this.deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(work.settings().turnSeconds());
    }

    String stopped() {
        if (remaining() <= 0) return "TURN_TIMEOUT";
        BigDecimal limit = work.settings().costUsd();
        if (limit.signum() == 0) return null;
        if (cost.compareTo(limit) >= 0) return "TURN_COST_LIMIT";
        return missingUsage ? "TURN_USAGE_UNKNOWN" : null;
    }

    void require() {
        String stop = stopped();
        if (stop != null) throw new ModelFailure(stop);
    }

    BigDecimal account(Result result) {
        var capacity = work.settings().capacity();
        BigDecimal estimate = capacity == null ? null : capacity.estimateCost(result.usage());
        if (estimate == null) missingUsage = true;
        else cost = cost.add(estimate);
        return estimate;
    }

    long remaining() {
        return TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
    }
}
