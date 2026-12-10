package com.linkmind.agent;

import com.linkmind.conversation.ConversationStore.Step;
import com.linkmind.conversation.ConversationStore.ToolProgress;
import tools.jackson.databind.JsonNode;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Tracks novelty of already-returned evidence within one turn. No retained row goes into a later model request. */
final class MemoryReadProgress {
    private static final Set<String> READS = Set.of("memory_search", "memory_get");
    private final Set<JsonNode> seen = new HashSet<>();
    private UUID previousReply;
    private UUID userInput;
    private int rounds;
    private boolean onlyReads = true;
    private boolean lastRoundAddedEvidence;

    void observe(UUID reply, UUID latestInput, List<ToolProgress> results) {
        if (results.isEmpty() || results.stream().anyMatch(result -> !READS.contains(result.tool()))) {
            onlyReads = false;
            return;
        }
        if (!onlyReads) return;
        if (!java.util.Objects.equals(latestInput, userInput)) {
            seen.clear();
            rounds = 0;
        }
        userInput = latestInput;
        previousReply = reply;
        rounds++;
        int before = seen.size();
        for (var result : results) {
            if (!"SUCCEEDED".equals(result.state()) || result.receipt() == null) continue;
            for (String field : List.of("revisions", "history", "pendingReview", "dateChoices")) {
                result.receipt().path(field).forEach(seen::add);
            }
        }
        lastRoundAddedEvidence = seen.size() > before;
    }

    boolean readyToAnswer(Step step, UUID latestInput) {
        return onlyReads && rounds >= 2 && !lastRoundAddedEvidence && latestInput != null
                && latestInput.equals(userInput) && step.nativeReplies().contains(previousReply);
    }

    static boolean isRead(String tool) { return READS.contains(tool); }
}
