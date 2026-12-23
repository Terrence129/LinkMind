package com.linkmind.conversation.turn;

import com.linkmind.conversation.ConversationMapper.ToolRow;
import com.linkmind.conversation.turn.Turn.ToolProgress;
import com.linkmind.conversation.turn.TurnJournal.ProtectedTool;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ProtectedToolTest {
    private final ObjectMapper json = new ObjectMapper();
    private final ProtectedTool policy = new ProtectedTool("restricted", Set.of("SOURCE_EXPIRED"));
    private final TurnJournal journal = new TurnJournal(null, json, null, null, 60, List.of(policy));
    private final UUID turn = UUID.randomUUID();
    private final UUID operation = UUID.randomUUID();

    @Test void oldLedgerPayloadIsNeverParsedForHistoryOrRecovery() {
        var row = new ToolRow(UUID.randomUUID(), operation, turn, 1, 0, "call", policy.name(), 1, 1,
                "hash", "FAILED", "sensitive diagnostic", "invalid JSON");
        assertEquals(new ToolProgress(operation, turn, 1, policy.name(), "FAILED", "MATERIAL_UNAVAILABLE", null),
                journal.progress(row));
    }

    @Test void toolReplayKeepsProgressAndExplicitReasonsOnly() {
        var receipt = json.createObjectNode().put("source", "private");
        for (String state : List.of("DISPATCHED", "SUCCEEDED", "FAILED", "SKIPPED", "UNKNOWN")) {
            for (String reason : List.of("SOURCE_EXPIRED", "TOOL_ARGUMENTS", "REQUIRES_SOLE_CALL")) {
                var event = new ToolProgress(operation, turn, 1, policy.name(), state, reason,
                        receipt, null, List.of("private-image"));
                var safe = journal.publicProgress(event);
                assertEquals(new ToolProgress(operation, turn, 1, policy.name(), state, reason, null), safe);
                assertEquals(safe, journal.publicProgress(safe));
            }
        }
        var forged = new ToolProgress(operation, turn, 1, policy.name(), "private", "private", receipt);
        var projected = journal.publicProgress(forged);
        assertEquals("UNKNOWN", projected.state());
        assertFalse(json.writeValueAsString(projected).contains("private"));
        assertThrows(IllegalArgumentException.class, () -> journal.appendEvent(turn, "tool", receipt));
        assertThrows(IllegalArgumentException.class, () -> journal.appendEvent(UUID.randomUUID(), "tool", forged));
    }

    @Test void ordinaryToolsKeepTheirDeclaredEvidence() {
        var row = new ToolRow(UUID.randomUUID(), operation, turn, 1, 0, "call", "ordinary", 1, 1,
                "hash", "SUCCEEDED", null, "{\"source\":\"public\"}");
        var ordinary = journal.progress(row);
        assertEquals("public", ordinary.receipt().path("source").asString());
        assertSame(ordinary, journal.publicProgress(ordinary));
        assertFalse(journal.protects(ordinary.tool()));
        assertTrue(journal.protects(policy.name()));
        assertThrows(IllegalArgumentException.class,
                () -> new TurnJournal(null, json, null, null, 60, List.of(policy, new ProtectedTool(policy.name()))));
    }
}
