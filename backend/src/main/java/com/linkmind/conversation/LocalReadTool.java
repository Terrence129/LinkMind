package com.linkmind.conversation;

import com.linkmind.model.ModelClient.Definition;
import tools.jackson.databind.JsonNode;

import java.util.Optional;
import java.util.UUID;

/** A bounded local query inside the current conversation transaction. No network I/O or writes.
 * Implementations must use the trusted scope and validate arguments before querying. */
public interface LocalReadTool {
    record Scope(String owner, UUID conversationId, String entry, long grantVersion) {}

    Definition definition();
    boolean available(Scope scope);
    Optional<JsonNode> read(Scope scope, JsonNode arguments);
}
