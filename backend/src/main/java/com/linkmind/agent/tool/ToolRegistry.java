package com.linkmind.agent.tool;

import com.linkmind.agent.tool.AgentTool.Policy;
import com.linkmind.model.ModelCatalog;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Component
public record ToolRegistry(List<AgentTool.Provider> providers) {
    public Snapshot snapshot(AgentTool.Scope scope) {
        var bound = new LinkedHashMap<String, AgentTool>();
        if (scope.turn().settings().protocol() != ModelCatalog.Protocol.COMPATIBLE_TEXT) {
            for (var provider : providers) {
                for (var tool : provider.tools(scope)) {
                    String name = tool.definition().name();
                    if (bound.putIfAbsent(name, tool) != null)
                        throw new IllegalStateException("Duplicate tool definition: " + name);
                }
            }
        }
        // A restricted ingress can require a single decision before exposing ordinary capabilities.
        if (bound.values().stream().anyMatch(t -> t.policy()==Policy.GATE))
            bound.values().removeIf(t -> t.policy()!=Policy.GATE);
        return new Snapshot(java.util.Collections.unmodifiableMap(bound));
    }

    public record Snapshot(Map<String, AgentTool> tools) {
        // Filter the binding itself so compaction cannot reintroduce other tools.
        public Snapshot after(List<String> succeeded) {
            if (succeeded.stream().map(tools::get).noneMatch(t -> t != null && t.policy() == Policy.PRIVATE_READ))
                return this;
            var reads = new LinkedHashMap<>(tools);
            reads.values().removeIf(t -> t.policy() != Policy.PRIVATE_READ);
            return new Snapshot(java.util.Collections.unmodifiableMap(reads));
        }

        public List<Definition> definitions() {
            return definitions(t -> t.policy() != Policy.SUMMARY);
        }

        public List<Definition> summaryTools() {
            return definitions(t -> t.policy() == Policy.SUMMARY);
        }

        private List<Definition> definitions(java.util.function.Predicate<AgentTool> include) {
            // A provider may own a mutable JSON schema. Freeze the copy actually sent.
            return tools.values().stream().filter(include)
                    .map(AgentTool::definition)
                    .map(d -> new Definition(d.name(), d.description(), d.parameters().deepCopy(), d.version(), d.strict())).toList();
        }
        public Optional<AgentTool> declared(String name, List<Definition> sent) {
            return Optional.ofNullable(tools.get(name)).filter(t -> sent.contains(t.definition()));
        }
    }
}
