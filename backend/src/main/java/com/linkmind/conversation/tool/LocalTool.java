package com.linkmind.conversation.tool;

import com.linkmind.agent.tool.AgentTool.Outcome;
import com.linkmind.agent.tool.AgentTool.Scope;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.model.ModelClient.Definition;
import tools.jackson.databind.JsonNode;

import java.util.UUID;

/** Bounded, transaction-local capabilities. Writes run alone. Never do network I/O here. */
public interface LocalTool {
    Definition definition();
    default Definition definition(Scope scope) { return definition(); }
    boolean available(Scope scope);

    /** Optional account lock, taken before main and worker conversation locks. */
    default void lockResource(String owner) {}

    Outcome execute(Scope scope, Turn work, int step, UUID operationId, JsonNode arguments);
}
