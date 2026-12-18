package com.linkmind.conversation.context;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.agent.tool.ToolRegistry;
import com.linkmind.conversation.memory.MemoryOperations;
import com.linkmind.conversation.turn.Turn.Step;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.work.WorkAccess;
import com.linkmind.memory.MemoryService;
import com.linkmind.memory.PersonalContext;
import com.linkmind.model.ModelClient.Input;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Resolve the audience under the same conversation lock as the history and declared tools. */
@Component
public record ConversationContext(List<Source> sources, MemoryService memory, MemoryOperations operations, ObjectMapper json) {
    public interface Source {
        String instructions(AgentTool.Scope scope, Optional<Assignment> worker);
        /** Resolve transient evidence outside the conversation lock, for the current request only. */
        default Input attach(Step step, Input request) { return request; }
    }

    public record Assignment(UUID id, String title, String goal) {}
    public record Snapshot(AgentTool.Scope scope, List<Input> instructions, PersonalContext background, ToolRegistry.Snapshot tools) {}

    public Snapshot capture(AgentTool.Scope scope, Optional<WorkAccess.Item> worker, ToolRegistry.Snapshot tools) {
        var background = scope.personal() && worker.isEmpty() ? memory.background(scope.turn().owner()) : PersonalContext.EMPTY;
        var assignment = worker.map(item -> new Assignment(item.id(), item.title(), item.goal()));
        var inputs = new ArrayList<Input>();
        // The same agent speaks everywhere. Outside the owner's own chats, only approved style notes apply.
        inputs.add(new Input("system", memory.voice(scope.turn().owner(), !(scope.personal() && worker.isEmpty())).voicePrompt(json)));
        if (!background.facts().isEmpty()) inputs.add(new Input("system", background.prompt(json)));
        for (var source : sources) {
            String text = source.instructions(scope, assignment);
            if (!text.isBlank()) inputs.add(new Input("system", text));
        }
        return new Snapshot(scope, List.copyOf(inputs), background, tools);
    }

    public void contribute(Turn turn, Step step, List<Input> inputs) {
        operations.contribute(turn, step, inputs);
    }

    public Map<UUID, List<String>> citations(Step step) {
        return operations.citedText(step);
    }

    public Optional<String> steeringContext(Turn turn, Step step, List<UUID> ids) {
        return operations.sourceClock(turn, step, ids);
    }
}
