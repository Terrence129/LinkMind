package com.linkmind.conversation.memory;

import com.linkmind.conversation.turn.Turn.ToolProgress;
import com.linkmind.conversation.work.WorkTools;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

class MemoryActivityTest {
    private final ObjectMapper json = new ObjectMapper();
    private final MemoryActivity activity = new MemoryActivity(null, json);

    @Test void pendingInventoryAndUncertainOperationsDoNotCreateSuccessfulActivity() {
        var pending = tool("memory_list", "SUCCEEDED", """
                {"status":"SUCCEEDED","revisions":[],"pendingReview":[{"statement":"separate pending claim"}]}
                """);
        assertNull(activity.summary(pending, null));
        assertFalse(activity.publicReceipt(pending).has("pendingReview"));
        assertNull(activity.summary(tool("memory_save", "SUCCEEDED", "{\"status\":\"PENDING\"}"), null));
        assertNull(activity.summary(tool("memory_save", "SUCCEEDED", "{\"status\":\"ALREADY_COMMITTED\"}"), null));
        assertNull(activity.summary(tool("memory_forget", "UNKNOWN", "{\"status\":\"SUCCEEDED\"}"), null));
    }

    @Test void countsARevisionOnlyOnceWhenItIsAlsoLinkedFromHistory() {
        var source = UUID.randomUUID();
        var published = json.createObjectNode().put("state", "PUBLISHED").put("itemId", UUID.randomUUID().toString())
                .put("revision", 1).put("statement", "current location").put("sourceId", source.toString()).put("quote", "current location");
        var receipt = json.createObjectNode().put("status", "SUCCEEDED");
        receipt.putArray("revisions").add(published);
        receipt.putArray("history").addObject().put("sourceId", source.toString()).put("quote", "previous location")
                .putArray("laterApplicableRevisions").add(published);
        var read = tool("memory_get", "SUCCEEDED", receipt.toString());

        assertEquals(new MemoryActivity.Summary(MemoryActivity.Kind.READ, 2), activity.summary(read, null));
        assertEquals(json.readTree("{\"status\":\"SUCCEEDED\"}"), activity.publicReceipt(read));
    }

    @Test void retainsExistingNonMemoryFactsInPublicWorkReceipts() {
        var memory = tool("memory_search", "SUCCEEDED", "{\"status\":\"SUCCEEDED\",\"revisions\":[{\"statement\":\"private receipt\"}]}");
        var rooms = tool("lookup_rooms", "SUCCEEDED", "{\"rooms\":[{\"name\":\"Meeting room\"}]}");
        var receipt = json.createObjectNode().put("state", "ACTIVE");
        receipt.putArray("receipts").add(json.valueToTree(memory)).add(json.valueToTree(rooms));
        var work = tool(WorkTools.READ, "SUCCEEDED", receipt.toString());

        var publicReceipt = activity.publicReceipt(work);
        assertFalse(publicReceipt.path("receipts").get(0).path("receipt").has("revisions"));
        assertEquals(rooms.receipt(), publicReceipt.path("receipts").get(1).path("receipt"));
        assertEquals("private receipt", work.receipt().path("receipts").get(0).path("receipt").path("revisions").get(0)
                .path("statement").asString());
    }

    private ToolProgress tool(String name, String state, String receipt) {
        return new ToolProgress(UUID.randomUUID(), UUID.randomUUID(), 1, name, state, null, json.readTree(receipt));
    }
}
