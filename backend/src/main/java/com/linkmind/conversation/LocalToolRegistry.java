package com.linkmind.conversation;

import com.linkmind.model.ModelClient.Definition;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

@Component
public final class LocalToolRegistry {
    private final Map<String, LocalTool> tools;

    LocalToolRegistry(List<LocalTool> available) {
        tools = available.stream().collect(Collectors.toUnmodifiableMap(t -> t.definition().name(), Function.identity()));
    }

    public boolean contains(String name) {
        return tools.containsKey(name);
    }

    void declare(LocalTool.Scope scope, List<Definition> definitions) {
        tools.values().stream().filter(t -> t.available(scope)).map(t -> t.definition(scope))
                .sorted(java.util.Comparator.comparing(Definition::name)).forEach(d -> {
                    if (definitions.stream().anyMatch(existing -> existing.name().equals(d.name()))) {
                        throw new IllegalStateException("Duplicate tool definition: " + d.name());
                    }
                    definitions.add(d);
                });
    }

    public LocalTool get(String name) {
        return java.util.Objects.requireNonNull(tools.get(name), "Unregistered local tool");
    }

    boolean admits(LocalTool.Scope scope, LocalTool tool, List<Definition> declared) {
        return tools.get(tool.definition().name()) == tool && tool.available(scope) && declared.contains(tool.definition(scope));
    }
}
