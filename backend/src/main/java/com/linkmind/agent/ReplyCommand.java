package com.linkmind.agent;

import com.linkmind.conversation.Turn;

/** Finalize an explicit UI command only after a complete answer. */
public interface ReplyCommand {
    String finish(Turn turn, Turn.Step step, ExecutionBudget budget);
}
