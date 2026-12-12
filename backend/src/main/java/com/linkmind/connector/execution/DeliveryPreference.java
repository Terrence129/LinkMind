package com.linkmind.connector.execution;

import com.linkmind.agent.tool.AgentTool.Scope;
import com.linkmind.connector.ConnectorMapper;
import com.linkmind.conversation.tool.LocalReadTool;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Optional;

@Component
record DeliveryPreference(ConnectorMapper db, ObjectMapper json) implements LocalReadTool {
    public Definition definition() {
        return new Definition("get_delivery_preference",
                "Read the default email recipient set by the owner for private deliveries. It does not select a "
                + "sending account, verify ownership or authorize sending. Ask privately if ambiguous.",
                json.readTree("""
                    {"type":"object","properties":{},"required":[],"additionalProperties":false}
                    """),1);
    }

    public boolean available(Scope scope) {
        return "MAIN".equals(scope.entry()) && db.preference(scope.owner()).filter(p -> !p.email().isEmpty()).isPresent();
    }

    public Optional<JsonNode> read(Scope scope,JsonNode args) {
        if (!args.isObject() || !args.isEmpty() || !"MAIN".equals(scope.entry())) return Optional.empty();
        return db.preference(scope.owner()).filter(p -> !p.email().isEmpty()).map(json::valueToTree);
    }
}
