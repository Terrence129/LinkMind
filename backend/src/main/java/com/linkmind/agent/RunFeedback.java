package com.linkmind.agent;

import com.linkmind.agent.tool.ToolDispatcher;
import com.linkmind.conversation.turn.Turn.Step;
import com.linkmind.model.ModelClient.Input;
import java.util.List;
import java.util.UUID;

/** Turn-local counters only. Never reintroduce text from a revoked tool receipt. */
final class RunFeedback {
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
                && step.nativeReplies().contains(previous);
    }

    void observe(Step step, ToolDispatcher.Batch batch) {
        if (!batch.reads() || batch.results().isEmpty()) {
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

    void contribute(Step step, int remaining, List<Input> base) {
        if (remaining == 0) {
            base.add(new Input("system", "This is the final decision within this turn's step budget. "
                    + "Use the available evidence, preserve any uncertainties and identify unfinished work."));
        } else if (repetitions > 0 && sameInput(step)) {
            base.add(new Input("system", "Recent read results appear unchanged. Remaining decisions after this one: " + remaining));
        }
    }
}
