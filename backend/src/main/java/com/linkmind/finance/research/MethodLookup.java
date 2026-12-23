package com.linkmind.finance.research;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.conversation.tool.LocalReadTool;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

@Component
final class MethodLookup implements LocalReadTool {
    private final ObjectMapper json;
    private final Definition definition;

    MethodLookup(ObjectMapper json) {
        this.json = json;
        this.definition = AgentTool.define("research_method",
                "Optional long-term business research notes, counterexamples and synthetic checks. " +
                "Use only needed topics. Index lists topics. Short questions can be answered directly. " +
                "No trading, subscriptions or automatic memory.", key -> {
                    var field = json.createObjectNode().put("type", "string");
                    var ids = field.putArray("enum").add("index");
                    ResearchMethod.catalog().forEach(m -> ids.add(m.id()));
                    return field;
                }, "method");
    }

    public Definition definition() { return definition; }

    public boolean available(AgentTool.Scope scope) { return scope.allowed() && scope.webOwner(); }

    public boolean retainReceipt() { return false; }

    public Optional<JsonNode> read(AgentTool.Scope scope, JsonNode args) {
        if (!available(scope) || !args.isObject() || args.size() != 1 || !args.path("method").isString())
            return Optional.empty();
        String id = args.get("method").asString();
        if ("index".equals(id)) return Optional.of(json.valueToTree(ResearchMethod.catalog()));
        return ResearchMethod.find(id).map(method -> {
            var resource = new ClassPathResource("finance/research/" + method.name() + ".md");
            try {
                return json.createObjectNode().put("method", id).put("version", method.entry().version())
                        .put("guidance", resource.getContentAsString(StandardCharsets.UTF_8).strip());
            } catch (IOException unavailable) {
                return json.createObjectNode().put("status", "METHOD_UNAVAILABLE");
            }
        });
    }
}
