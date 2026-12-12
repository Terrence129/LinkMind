package com.linkmind.conversation;

import com.linkmind.action.RoomTools.Outcome;
import com.linkmind.conversation.ConversationStore.Work;
import com.linkmind.model.ModelClient.Definition;
import com.linkmind.model.ModelCatalog.Choice;
import tools.jackson.databind.JsonNode;

import java.util.UUID;

/** Bounded, transaction-local capabilities. Writes run alone. Never do network I/O here. */
public interface LocalTool {
    record Scope(String owner, UUID conversationId, String entry, long grantVersion, Choice choice, boolean ownerIngress) {
        boolean webOwner() {
            return !ownerIngress && ("CHAT".equals(entry) || "MAIN".equals(entry));
        }
    }

    Definition definition();
    default Definition definition(Scope scope) { return definition(); }
    boolean available(Scope scope);

    /** Optional account lock, taken before main and worker conversation locks. */
    default void lockResource(String owner) {}

    Outcome execute(Scope scope, Work work, int step, UUID operationId, JsonNode arguments);
}
