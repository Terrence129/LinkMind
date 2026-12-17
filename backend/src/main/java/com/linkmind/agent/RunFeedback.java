package com.linkmind.agent;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.agent.tool.ToolDispatcher;
import com.linkmind.conversation.turn.Turn.Proposal;
import com.linkmind.conversation.turn.Turn.Step;
import com.linkmind.model.ModelClient.Input;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Turn-local counters only. Never reintroduce text from a revoked tool receipt. */
final class RunFeedback {
    private final Map<String, Reads> reads = new HashMap<>();
    private long previousBudget;
    private long slowestRound;

    // Measure a full model + tools round. Leave the last such interval for an answer.
    boolean reserveAnswer(long remainingMillis, boolean afterTools) {
        if (afterTools && previousBudget > 0)
            slowestRound = Math.max(slowestRound, previousBudget - remainingMillis);
        previousBudget = remainingMillis;
        return afterTools && remainingMillis <= slowestRound;
    }

    /** One counter per declared capability. Only fingerprints survive a batch. */
    private static final class Reads {
        final AgentTool.ReadPolicy policy;
        final Set<String> arguments = new HashSet<>();
        final Set<String> evidence = new HashSet<>();
        int attempts;
        int stalled;

        Reads(AgentTool.ReadPolicy policy) { this.policy = policy; }

        boolean exhausted() {
            return attempts >= policy.maxUses() || stalled >= policy.stalledBatches();
        }

        String reserve(Proposal proposal) {
            if (exhausted()) return "TOOL_READ_LIMIT";
            if (!arguments.add(proposal.fingerprint())) return "DUPLICATE_READ";
            attempts++;
            return null;
        }
    }

    String reserve(AgentTool tool, Proposal proposal) {
        if (tool.readPolicy() == null) return null;
        return reads.computeIfAbsent(proposal.name(), key -> new Reads(tool.readPolicy())).reserve(proposal);
    }

    void failed(Proposal proposal) {
        var state = reads.get(proposal.name());
        if (state != null) state.arguments.remove(proposal.fingerprint());
    }

    boolean available(String tool) {
        var state = reads.get(tool);
        return state == null || !state.exhausted();
    }

    private UUID previous;
    private UUID userInput;
    private int fingerprint;
    private int repetitions;

    private UUID latestInput(Step step) {
        for (var message : step.context().reversed()) {
            if ("user".equals(message.role())) return message.id();
        }
        return null;
    }

    private boolean sameInput(Step step) {
        return previous != null && userInput != null && userInput.equals(latestInput(step))
                && step.nativeReplies().containsKey(previous);
    }

    void observe(Step step, ToolDispatcher.Batch batch) {
        var progress = new HashMap<Reads, Boolean>();
        for (var result : batch.results()) {
            var state = reads.get(result.tool());
            if (state == null) continue;
            boolean added = "SUCCEEDED".equals(result.state()) && result.receipt() != null
                    && state.evidence.addAll(state.policy.evidence().apply(result.receipt()));
            progress.merge(state, added, Boolean::logicalOr);
        }
        progress.forEach((state, added) -> state.stalled = added ? 0 : state.stalled + 1);
        if (!progress.isEmpty() || !batch.reads() || batch.results().isEmpty()) {
            previous = null;
            repetitions = 0;
            return;
        }
        int current = 1;
        for (var result : batch.results()) {
            current = 31 * current + result.evidenceHash();
        }
        repetitions = sameInput(step) && current == fingerprint ? repetitions + 1 : 0;
        previous = step.assistant().id();
        userInput = latestInput(step);
        fingerprint = current;
    }

    Step plan(Step step, int decision, int maxSteps, List<Input> base) {
        contribute(step, maxSteps - decision, base);
        return step.forDecision(decision, step.definitions().stream()
                .filter(d -> available(d.name()))
                .filter(d -> decision < maxSteps
                        || step.declared(d.name()).orElseThrow().policy().completion() != AgentTool.Completion.CONTINUE)
                .toList());
    }

    void contribute(Step step, int remaining, List<Input> base) {
        reads.forEach((name, state) -> {
            if (state.exhausted()) {
                base.add(new Input("system", name + " is closed for this turn. Use available evidence and state any uncertainty."));
            } else if (state.stalled > 0) {
                base.add(new Input("system", name + " produced no new evidence. Reuse prior results or change approach."));
            }
        });
        if (remaining == 0) {
            base.add(new Input("system", "This is the final decision within this turn's budget. "
                    + "Give a concise answer using available evidence, preserving uncertainty and identifying unfinished work."));
        } else if (repetitions > 0 && sameInput(step)) {
            base.add(new Input("system", "Recent read results appear unchanged. Remaining decisions after this one: " + remaining));
        }
    }
}
