package com.linkmind.agent;

import com.linkmind.agent.ToolCallParser.ParsedCall;
import com.linkmind.agent.ToolDispatcher.Policy;
import com.linkmind.conversation.ConversationStore.Step;
import com.linkmind.conversation.ConversationStore.ToolProgress;
import com.linkmind.conversation.ConversationStore.Work;

import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;

/** One binding owns both execution policy and invocation. Authorization stays inside the transaction. */
record ToolCapability(Predicate<String> handles, Function<String,Policy> policy, Handler handler, Group group) {
    ToolCapability(Predicate<String> handles, Policy policy, Handler handler) {
        this(handles, ignored -> policy, handler, null);
    }

    interface Handler {
        ToolProgress execute(Work work, Step step, ParsedCall call, ExecutionBudget budget, String stop);
    }

    interface Group {
        List<ToolProgress> execute(Work work, Step step, List<ParsedCall> calls, ExecutionBudget budget);
    }
}
