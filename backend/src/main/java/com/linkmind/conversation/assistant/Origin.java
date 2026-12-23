package com.linkmind.conversation.assistant;

import java.util.UUID;

/** Internal authorization evidence. Only a verified Web submission can be an OWNER_WEB origin.
 * Ordinary CHAT actions need no active MAIN. Delegation requires both grants and the current generation. */
public record Origin(String owner, UUID conversationId, UUID turnId, UUID messageId, String messageRevision,
                     UUID operationId, long originGrantVersion, UUID mainId, Long mainGrantVersion,
                     long assistantGeneration, String destinationKind) {
    public boolean canDelegate() {
        return mainId != null && mainGrantVersion != null;
    }
}
