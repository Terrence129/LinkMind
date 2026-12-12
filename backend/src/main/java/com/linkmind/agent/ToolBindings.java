package com.linkmind.agent;

import com.linkmind.action.RoomTools;
import com.linkmind.agent.ToolCallParser.ParsedCall;
import com.linkmind.agent.ToolDispatcher.Policy;
import com.linkmind.conversation.ConversationStore.Step;
import com.linkmind.conversation.ConversationStore.ToolProgress;
import com.linkmind.conversation.ConversationStore.Work;
import com.linkmind.conversation.ConversationStore;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

@Component
record ToolBindings(ConversationStore store, RoomTools tools, List<ToolCapability> capabilities) {
    record Bound(Policy policy, ToolCapability.Handler handler, ToolCapability.Group group) {}

    Optional<Bound> registered(String name) {
        return capabilities.stream().filter(binding -> binding.handles().test(name)).reduce((a, b) -> {
            throw new IllegalStateException("Ambiguous capability " + name);
        }).map(c -> new Bound(c.policy().apply(name), c.handler(), c.group()));
    }

    Bound resolve(Work work, String name) {
        return registered(name).orElseGet(() -> {
            var policy = tools.available(work.owner()).stream().filter(t -> t.definition().name().equals(name))
                    .map(t -> t.externalEffect() ? Policy.WRITE : Policy.PARALLEL).findFirst().orElse(Policy.WRITE);
            return new Bound(policy, this::external, null);
        });
    }

    private ToolProgress external(Work work, Step step, ParsedCall call, ExecutionBudget budget, String stop) {
        String id = call.proposal().id();
        var room = tools.arguments(call.raw());
        var dispatch = store.authorizeTool(work,step,id,room.isPresent(),stop == null ? budget.stopped() : stop);
        if (dispatch.tool()==null) return dispatch.progress();
        var result = tools.invoke(dispatch.tool(), dispatch.progress().operationId(), room.orElseThrow(), budget.remaining());
        return store.settleTool(work,id,result);
    }
}
