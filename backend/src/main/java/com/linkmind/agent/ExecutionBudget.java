package com.linkmind.agent;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.model.ModelClient.Result;
import com.linkmind.model.ModelFailure;
import com.linkmind.media.MediaReader;
import java.math.BigDecimal;
import java.util.concurrent.TimeUnit;

public final class ExecutionBudget {
    final MediaReader.Current attachments = new MediaReader.Current();
    final RunFeedback feedback = new RunFeedback();
    private final Turn turn;
    final long deadline;
    private BigDecimal cost = BigDecimal.ZERO;
    private boolean missingUsage;
    boolean retriedContinuation;
    final RecoveryPolicy recovery = new RecoveryPolicy();
    boolean effects;
    boolean uncertain;

    public ExecutionBudget(Turn turn) {
        this.turn = turn;
        this.deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(turn.settings().turnSeconds());
    }

    public String reserve(AgentTool tool, Turn.Proposal proposal) {
        return feedback.reserve(tool, proposal);
    }

    public String stopped() {
        if (remaining() <= 0) return "TURN_TIMEOUT";
        BigDecimal limit = turn.settings().costUsd();
        if (limit.signum() == 0) return null;
        if (cost.compareTo(limit) >= 0) return "TURN_COST_LIMIT";
        return missingUsage ? "TURN_USAGE_UNKNOWN" : null;
    }

    void require() {
        String stop = stopped();
        if (stop != null) throw new ModelFailure(stop);
    }

    public BigDecimal account(Result result) {
        var capacity = turn.settings().capacity();
        BigDecimal estimate = capacity == null ? null : capacity.estimateCost(result.usage());
        if (estimate == null) missingUsage = true;
        else cost = cost.add(estimate);
        return estimate;
    }

    public void observed(Turn.Proposal proposal, Turn.ToolProgress result, boolean read) {
        if ("FAILED".equals(result.state())) feedback.failed(proposal);
        if ("UNKNOWN".equals(result.state()) || "DISPATCHED".equals(result.state())
                || (result.receipt()!=null && "UNKNOWN".equals(result.receipt().path("status").asString("")))) uncertain = true;
        if (!read && "SUCCEEDED".equals(result.state())) effects = true;
    }

    public long remaining() {
        return TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
    }
}
