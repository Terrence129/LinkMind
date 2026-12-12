package com.linkmind.conversation.tool;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.agent.tool.AgentTool.Outcome;
import com.linkmind.agent.tool.AgentTool.Scope;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.model.ModelClient.Definition;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.Optional;
import java.util.UUID;

/** A bounded local query inside the current conversation transaction. No network I/O or business writes. Source tracking belongs to this transaction.
 * Implementations must use the trusted scope and validate arguments before querying. */
public interface LocalReadTool extends LocalTool {
    Optional<JsonNode> read(Scope scope, JsonNode arguments);

    static Definition search(String name, String description, boolean advertiseLimit) {
        return AgentTool.define(name, description, key -> {
            var field = JsonNodeFactory.instance.objectNode();
            if ("offset".equals(key)) return field.put("type", "integer").put("minimum", 0);
            field.put("type", "string");
            if (advertiseLimit) field.put("maxLength", 200);
            return field;
        }, "query", "offset");
    }

    static boolean validSearch(JsonNode args) {
        var query = args.path("query");
        var offset = args.path("offset");
        return args.isObject() && args.size() == 2 && query.isString() && query.asString().length() <= 200
                && offset.isIntegralNumber() && offset.canConvertToInt() && offset.asInt() >= 0;
    }

    /** Sensitive results are supplied only to this in-flight model exchange. */
    default boolean transientReceipt() { return false; }

    /** A projection of existing messages need not make a second permanent copy. */
    default boolean retainReceipt() { return !transientReceipt(); }

    default Outcome execute(Scope scope, Turn work, int step, UUID operationId, JsonNode arguments) {
        return read(scope, arguments).map(value -> new Outcome("SUCCEEDED", null, value))
                .orElseGet(() -> new Outcome("SKIPPED", "TOOL_ARGUMENTS", null));
    }
}
