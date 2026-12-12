package com.linkmind.conversation;

import com.linkmind.model.ModelClient.Definition;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

@Component
public final class LocalReadRegistry {
    private final Map<String, LocalReadTool> tools;

    LocalReadRegistry(List<LocalReadTool> available) {
        tools = available.stream().collect(Collectors.toUnmodifiableMap(t -> t.definition().name(), Function.identity()));
    }

    public boolean contains(String name) {
        return tools.containsKey(name);
    }

    void declare(LocalReadTool.Scope scope, List<Definition> definitions) {
        tools.values().stream().filter(t -> t.available(scope)).map(LocalReadTool::definition)
                .sorted(java.util.Comparator.comparing(Definition::name)).forEach(d -> {
                    if (definitions.stream().anyMatch(existing -> existing.name().equals(d.name()))) {
                        throw new IllegalStateException("Duplicate tool definition: " + d.name());
                    }
                    definitions.add(d);
                });
    }

    Optional<LocalReadTool> resolve(LocalReadTool.Scope scope, Definition declared) {
        return Optional.ofNullable(tools.get(declared.name()))
                .filter(t -> t.available(scope) && t.definition().equals(declared));
    }
}
