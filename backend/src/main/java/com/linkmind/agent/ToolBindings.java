package com.linkmind.agent;

import com.linkmind.action.RoomTools;
import com.linkmind.agent.ToolCallParser.ParsedCall;
import com.linkmind.agent.ToolDispatcher.Policy;
import com.linkmind.conversation.ConversationStore;
import com.linkmind.conversation.ConversationStore.Step;
import com.linkmind.conversation.ConversationStore.ToolProgress;
import com.linkmind.conversation.ConversationStore.Work;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

@Component
record ToolBindings(ConversationStore store, RoomTools tools, List<ToolCapability> capabilities) {
    private Optional<ToolCapability> resolve(String name) {
        return capabilities.stream().filter(binding -> binding.handles().test(name)).reduce((a,b) -> {
            throw new IllegalStateException("Ambiguous capability " + name);
        });
    }

    Policy policy(String name) {
        return resolve(name).map(binding -> binding.policy().apply(name)).orElse(Policy.WRITE);
    }

    Policy policy(Work work, String name) {
        return resolve(name).map(binding -> binding.policy().apply(name)).orElseGet(() ->
                tools.available(work.owner()).stream().filter(t -> t.definition().name().equals(name))
                        .map(t -> t.externalEffect() ? Policy.WRITE : Policy.PARALLEL).findFirst().orElse(Policy.WRITE));
    }

    boolean isWrite(Work work, String name) { return !policy(work,name).read(); }

    boolean batchable(ParsedCall call) {
        return resolve(call.proposal().name()).map(ToolCapability::group).isPresent();
    }

    List<ToolProgress> executeTogether(Work work, Step step, List<ParsedCall> calls, ExecutionBudget budget) {
        return resolve(calls.getFirst().proposal().name()).orElseThrow().group().execute(work,step,calls,budget);
    }

    ToolProgress execute(Work work, Step step, ParsedCall call, ExecutionBudget budget, String stop) {
        var binding = resolve(call.proposal().name());
        if (binding.isPresent()) return binding.get().handler().execute(work,step,call,budget,stop);
        String id = call.proposal().id();
        var room = tools.arguments(call.raw());
        var dispatch = store.authorizeTool(work,step,id,room.isPresent(),stop == null ? budget.stopped() : stop);
        if (dispatch.tool()==null) return dispatch.progress();
        var result = tools.invoke(dispatch.tool(), dispatch.progress().operationId(), room.orElseThrow(), budget.remaining());
        return store.settleTool(work,id,result);
    }
}
