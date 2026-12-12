package com.linkmind.conversation.tool;

import com.linkmind.agent.tool.AgentTool.Outcome;
import com.linkmind.agent.tool.AgentTool.Scope;
import com.linkmind.conversation.turn.Turn;
import tools.jackson.databind.JsonNode;

import java.util.Optional;
import java.util.UUID;

/** A bounded local query inside the current conversation transaction. No network I/O or business writes. Source tracking belongs to this transaction.
 * Implementations must use the trusted scope and validate arguments before querying. */
public interface LocalReadTool extends LocalTool {
    Optional<JsonNode> read(Scope scope, JsonNode arguments);

    /** Sensitive results are supplied only to this in-flight model exchange. */
    default boolean transientReceipt() { return false; }

    /** A projection of existing messages need not make a second permanent copy. */
    default boolean retainReceipt() { return !transientReceipt(); }

    default Outcome execute(Scope scope, Turn work, int step, UUID operationId, JsonNode arguments) {
        return read(scope, arguments).map(value -> new Outcome("SUCCEEDED", null, value))
                .orElseGet(() -> new Outcome("SKIPPED", "TOOL_ARGUMENTS", null));
    }
}
