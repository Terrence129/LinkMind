package com.linkmind.conversation;

import com.linkmind.action.RoomTools.Outcome;
import com.linkmind.conversation.ConversationStore.Work;
import tools.jackson.databind.JsonNode;

import java.util.Optional;
import java.util.UUID;

/** A bounded local query inside the current conversation transaction. No network I/O or writes.
 * Implementations must use the trusted scope and validate arguments before querying. */
public interface LocalReadTool extends LocalTool {
    Optional<JsonNode> read(Scope scope, JsonNode arguments);

    default Outcome execute(Scope scope, Work work, int step, UUID operationId, JsonNode arguments) {
        return read(scope, arguments).map(value -> new Outcome("SUCCEEDED", null, value))
                .orElseGet(() -> new Outcome("SKIPPED", "TOOL_ARGUMENTS", null));
    }
}
