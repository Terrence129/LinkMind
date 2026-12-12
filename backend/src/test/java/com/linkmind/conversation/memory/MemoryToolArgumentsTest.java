package com.linkmind.conversation.memory;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class MemoryToolArgumentsTest {
    @Test void explicitPersonalSearchDefaultSurvivesToolNormalization() {
        var json = new ObjectMapper();
        var tools = new MemoryTools(json);
        var raw = json.createObjectNode().putNull("subject").putNull("namedSubject");
        assertTrue(tools.arguments("memory_search", raw).has("subject"));
        assertFalse(tools.arguments("memory_search", raw).has("namedSubject"));
        assertFalse(tools.arguments("memory_save", raw).has("subject"));
        assertFalse(tools.arguments("memory_search", json.createObjectNode()).has("subject"));
    }
    @Test void searchAndGetPreserveUnresolvedVersusExplicitlyCurrentPeriod() {
        var json = new ObjectMapper();
        var tools = new MemoryTools(json);
        var raw = json.createObjectNode().putNull("targetPeriod");
        for (var read : java.util.List.of("memory_search", "memory_get")) {
            assertTrue(tools.arguments(read, raw).path("targetPeriod").isNull());
            assertTrue(tools.arguments(read, json.createObjectNode()).path("targetPeriod").isMissingNode());
            var present=json.createObjectNode();
            present.putObject("targetPeriod").putNull("from").putNull("until");
            assertEquals(present,tools.arguments(read,present));
        }
    }
}
