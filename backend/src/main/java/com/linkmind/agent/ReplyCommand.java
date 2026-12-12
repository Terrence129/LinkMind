package com.linkmind.agent;

import com.linkmind.conversation.turn.Turn;
/** Finalize an explicit UI command only after a complete answer. */
public interface ReplyCommand {
    String finish(Turn turn, Turn.Step step, ExecutionBudget budget);
}
