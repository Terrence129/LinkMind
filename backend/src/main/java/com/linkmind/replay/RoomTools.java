package com.linkmind.replay;

import com.linkmind.agent.tool.AgentTool.Outcome;
import com.linkmind.agent.tool.AgentTool;
import com.linkmind.conversation.tool.ToolExecution;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Local tools for conversation acceptance. The configured route never comes from model arguments. */
@Component
@org.springframework.context.annotation.Profile({"replay", "model-integration"})
public class RoomTools implements AgentTool.Provider, AgentTool.History {
    private final ToolExecution actions;
    private final ObjectMapper json;
    private final URI origin;
    private final String key;
    private final Set<String> owners;
    private final List<Tool> available;

    public RoomTools(ToolExecution actions, ObjectMapper json, Environment env,
                     @Value("${linkmind.replay.tool-origin}") String origin,
                     @Value("${linkmind.replay.tool-key}") String key) {
        this.actions = actions;
        this.json = json;
        boolean replay = env.matchesProfiles("replay");
        boolean integration = env.matchesProfiles("model-integration");
        this.owners = replay ? Set.of("replay-a", "replay-b")
                : integration ? Set.of("model-check-a", "model-check-b") : Set.of();
        this.key = key;
        this.origin = owners.isEmpty() || origin.isBlank() ? null : URI.create(origin);
        if (this.origin == null) {
            this.available = List.of();
            return;
        }
        if (!"http".equals(this.origin.getScheme()) || !"127.0.0.1".equals(this.origin.getHost())
                || this.origin.getRawUserInfo() != null || this.origin.getRawFragment() != null
                || this.origin.getRawQuery() != null || !Set.of("", "/").contains(this.origin.getRawPath())
                || key.isBlank()) {
            throw new IllegalArgumentException("Tool fixture requires a loopback origin and its own credential");
        }
        JsonNode parameters = json.readTree("""
                {"type":"object","properties":{
                    "hour":{"type":"integer","description":"Local start hour, 0 to 23"},
                    "capacity":{"type":"integer","description":"Minimum number of seats"}
                },"required":["hour","capacity"],"additionalProperties":false}
                """);
        var lookup = new Tool(new Definition("lookup_rooms",
                "Read meeting room availability for the exact requested local start hour and capacity. "
                        + "A result for one start hour only describes that hour. This tool makes no reservation.",
                parameters, 1), false);
        var reserve = new Tool(new Definition("reserve_room",
                "Record a room reservation in the test system. Creates a reservation and returns a receipt.",
                parameters, 1), true);
        this.available = replay ? List.of(lookup, reserve) : List.of(lookup);
    }

    public List<Tool> available(String owner) {
        return owners.contains(owner) ? available : List.of();
    }

    public Optional<RoomRequest> arguments(JsonNode args) {
        if (!args.isObject() || args.size() != 2 || !args.path("hour").isIntegralNumber()
                || !args.path("capacity").isIntegralNumber()
                || !args.path("hour").canConvertToInt() || !args.path("capacity").canConvertToInt()) {
            return Optional.empty();
        }
        int hour = args.path("hour").asInt();
        int capacity = args.path("capacity").asInt();
        return hour >= 0 && hour <= 23 && capacity >= 1 && capacity <= 1000
                ? Optional.of(new RoomRequest(hour, capacity)) : Optional.empty();
    }

    public Outcome invoke(Tool tool, UUID operationId, RoomRequest request, long remainingMillis) {
        if (origin == null || !available.contains(tool)) {
            return new Outcome("FAILED", "TOOL_UNAVAILABLE", null);
        }
        var path = tool.externalEffect() ? "/tools/reserve" : "/tools/rooms";
        HttpURLConnection connection = null;
        try {
            int timeout = (int) Math.clamp(remainingMillis, 1, 25_000);
            byte[] body = json.writeValueAsBytes(Map.of("hour", request.hour(), "capacity", request.capacity(),
                    "operationId", operationId));
            connection = (HttpURLConnection) origin.resolve(path).toURL().openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(Math.min(3000, timeout));
            connection.setReadTimeout(timeout);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("Authorization", "Bearer " + key);
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(body.length);
            try (var output = connection.getOutputStream()) {
                output.write(body);
            }
            int status = connection.getResponseCode();
            if (status >= 400 && status < 500) {
                return new Outcome("FAILED", "TOOL_REJECTED", null);
            }
            if (status == 200) {
                try (var input = connection.getInputStream()) {
                    byte[] received = input.readNBytes(65_537);
                    if (received.length <= 65_536) {
                        JsonNode receipt = json.readTree(received);
                        if (receipt != null && (tool.externalEffect()
                                ? receipt.path("reserved").asBoolean(false) && operationId.toString().equals(receipt.path("operationId").asString())
                                : receipt.path("rooms").isArray())) {
                            var verified = (tools.jackson.databind.node.ObjectNode) receipt;
                            verified.set("query", json.valueToTree(request));
                            return new Outcome("SUCCEEDED", null, verified);
                        }
                    }
                }
            }
        } catch (IOException | tools.jackson.core.JacksonException failure) {
            // An interrupted request does not establish whether a write reached its destination.
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
        return new Outcome(tool.externalEffect() ? "UNKNOWN" : "FAILED", "TOOL_RECEIPT_MISSING", null);
    }

    public record Tool(Definition definition, boolean externalEffect) {}
    public record RoomRequest(int hour, int capacity) {}

    public boolean inheritable(String owner, String name) {
        return available(owner).stream().anyMatch(t -> t.definition().name().equals(name));
    }

    public List<AgentTool> tools(AgentTool.Scope scope) {
        if (!scope.allowed() || "EXTERNAL".equals(scope.entry())) return List.of();
        return available(scope.turn().owner()).stream()
                .filter(t -> !t.externalEffect() || (!scope.queued() && !"WORKER".equals(scope.entry())))
                .map(t -> new AgentTool(t.definition(), t.externalEffect() ? AgentTool.Policy.WRITE : AgentTool.Policy.PARALLEL, c -> {
                    var request = arguments(c.arguments());
                    var dispatch = actions.authorizeTool(c.turn(), c.step(), c.id(), t.definition(), t.externalEffect(),
                            request.isPresent(), c.budget().stopped());
                    if (!dispatch.acquired()) return dispatch.progress();
                    var outcome = invoke(t, dispatch.progress().operationId(), request.orElseThrow(), c.budget().remaining());
                    return actions.settleTool(c.turn(), c.id(), outcome);
                })).toList();
    }
}
