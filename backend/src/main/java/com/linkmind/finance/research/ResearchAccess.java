package com.linkmind.finance.research;

import java.util.UUID;

/** Work checks this at registration, dispatch and delivery in addition to its own scope grant.
 * This check never grants access to claim text or to the originating conversation. */
public interface ResearchAccess {
    boolean active(String owner, UUID originConversation, Research.Rev revision);
}
