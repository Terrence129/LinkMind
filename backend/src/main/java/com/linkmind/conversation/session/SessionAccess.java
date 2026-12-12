package com.linkmind.conversation.session;

import com.linkmind.conversation.ConversationMapper.ToolRow;

import java.util.List;
import java.util.UUID;

/** Visibility and inherited evidence for the current request. */
public interface SessionAccess {
    boolean available(UUID id);
    List<ToolRow> inheritedFacts(UUID child);
}
