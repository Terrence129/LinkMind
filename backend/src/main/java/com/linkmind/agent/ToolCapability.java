package com.linkmind.agent;

import com.linkmind.agent.ToolCallParser.ParsedCall;
import com.linkmind.agent.ToolDispatcher.Policy;
import com.linkmind.conversation.ConversationStore.Step;
import com.linkmind.conversation.ConversationStore.ToolProgress;
import com.linkmind.conversation.ConversationStore.Work;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** One binding owns both execution policy and invocation. Authorization stays inside the transaction. */
record ToolCapability(Predicate<String> handles, Function<String, Policy> policy, Handler handler, Group group) {
    ToolCapability(Predicate<String> handles, Policy policy, Handler handler) {
        this(handles, ignored -> policy, handler, null);
    }

    static ToolCapability local(Predicate<String> handles, Function<String, Policy> policy, Local handler) {
        return new ToolCapability(handles, policy, (work, step, call, budget, stop) ->
                handler.execute(work, step, call.proposal().id(), call.raw(),
                        () -> stop == null ? budget.stopped() : stop), null);
    }

    interface Local {
        ToolProgress execute(Work work, Step step, String callId, JsonNode arguments,
                             Supplier<String> stop);
    }

    interface Handler {
        ToolProgress execute(Work work, Step step, ParsedCall call, ExecutionBudget budget, String stop);
    }

    interface Group {
        List<ToolProgress> execute(Work work, Step step, List<ParsedCall> calls, ExecutionBudget budget);
    }
}
