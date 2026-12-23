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
import com.linkmind.model.ModelDisclosure;
import com.linkmind.conversation.session.Session.Message;
import java.net.URI;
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

    /** A provider may supply a local result instead of streaming unverified model output. */
    public interface Protection extends Source {
        boolean guards(AgentTool.Scope scope, List<UUID> ordinaryOperations);
        boolean ordinary(Turn.ToolProgress receipt);
        boolean available(String tool);
        boolean current(AgentTool.Scope scope, Turn.ToolProgress projection);
        boolean protects(String tool, int version);
        Turn.ToolProgress project(Step step, Turn.ToolProgress progress);
        boolean allow(Step call, URI destination, ModelDisclosure.Manifest sent);
        String summary(Step call);
        List<Message> visible(AgentTool.Scope scope, List<Message> history);
    }

    public List<Protection> protections() {
        return sources.stream().filter(Protection.class::isInstance).map(Protection.class::cast).toList();
    }

    public boolean reusable(String tool, Integer version) {
        return protections().stream().noneMatch(p -> p.protects(tool, version == null ? 0 : version));
    }

    public record Assignment(UUID id, String title, String goal) {}
    public record Snapshot(AgentTool.Scope scope, List<Input> instructions, PersonalContext background,
                           ToolRegistry.Snapshot tools, Protection protection) {
        public Snapshot(AgentTool.Scope scope, List<Input> instructions, PersonalContext background, ToolRegistry.Snapshot tools) {
            this(scope, instructions, background, tools, null);
        }
    }

    public Snapshot capture(AgentTool.Scope scope, Optional<WorkAccess.Item> worker, ToolRegistry.Snapshot tools) {
        return capture(scope,worker,tools,List.of());
    }

    Snapshot capture(AgentTool.Scope scope, Optional<WorkAccess.Item> worker, ToolRegistry.Snapshot tools,
                     java.util.Collection<Input> exchanges) {
        var ordinary = exchanges.stream().flatMap(i -> i.disclosures().stream()).filter(d -> !d.protectedInput())
                .map(ModelDisclosure::operationId).toList();
        var protection = protections().stream().filter(p -> p.guards(scope,ordinary)).findFirst().orElse(null);
        if (protection != null) {
            var local = new java.util.LinkedHashMap<>(tools.tools());
            local.keySet().removeIf(name -> !protection.available(name));
            tools = new ToolRegistry.Snapshot(java.util.Collections.unmodifiableMap(local));
        }
        var background = protection == null && scope.personal() && worker.isEmpty()
                ? memory.background(scope.turn().owner()) : PersonalContext.EMPTY;
        var assignment = worker.map(item -> new Assignment(item.id(), item.title(), item.goal()));
        var inputs = new ArrayList<Input>();
        if (!background.facts().isEmpty()) inputs.add(new Input("system", background.prompt(json)));
        for (var source : sources) {
            String text = source.instructions(scope, assignment);
            if (!text.isBlank()) inputs.add(new Input("system", text));
        }
        if (scope.turn() != null && scope.turn().settings() != null
                && scope.turn().settings().protocol() == com.linkmind.model.ModelCatalog.Protocol.COMPATIBLE_TEXT)
            inputs.add(new Input("system", "No tools on this route. You cannot verify fresh facts or perform actions. Explain any relevant gap."));
        return new Snapshot(scope, List.copyOf(inputs), background, tools, protection);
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
