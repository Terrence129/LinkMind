package com.linkmind.conversation.memory;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class MemoryToolArgumentsTest {
    @Test void malformedAndWrappedWriteArgumentsAreRejectedWithoutGuessing() {
        var json = new ObjectMapper();
        var correct = json.createObjectNode().put("statement", "Always include a total").putNull("validFrom");
        for (var tool : java.util.List.of("memory_save", "memory_revise")) {
            assertFalse(MemoryTools.invalidStatement(tool, correct));
            assertTrue(MemoryTools.invalidStatement(tool, json.nullNode()));
            assertTrue(MemoryTools.invalidStatement(tool, json.createObjectNode().set("arguments", correct)));
            assertTrue(MemoryTools.invalidStatement(tool, json.createObjectNode().put("arguments", correct.toString())));
        }
        assertFalse(MemoryTools.invalidStatement("memory_search", json.createObjectNode()));
    }

    @Test void explicitPersonalSearchDefaultSurvivesToolNormalization() {
        var json = new ObjectMapper();
        var tools = new MemoryTools(json);
        var raw = json.createObjectNode().putNull("subject").putNull("namedSubject");
        assertTrue(tools.arguments("memory_search", raw).has("subject"));
        assertFalse(tools.arguments("memory_search", raw).has("namedSubject"));
        assertFalse(tools.arguments("memory_save", raw).has("subject"));
        assertEquals("owner", tools.arguments("memory_search", json.createObjectNode().put("query","休假")).path("subject").asString());
        assertEquals("owner", tools.arguments("memory_search", raw.put("subject","everyone")).path("subject").asString());
        var shared=tools.arguments("memory_search", raw.put("scopeBasis","共同旅行"));
        assertEquals("everyone", shared.path("subject").asString());
        assertEquals("共同旅行", shared.path("scopeBasis").asString());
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
            assertEquals(present.path("targetPeriod"),tools.arguments(read,present).path("targetPeriod"));
        }
    }

    @Test void asOfSupportsOneDayOrAnExclusiveEndWithoutMutatingTheProposedCall() {
        var json = new ObjectMapper();
        var tools = new MemoryTools(json);
        for (var read : java.util.List.of("memory_search", "memory_get")) {
            var raw = json.createObjectNode().put("asOf","2027-01-07");
            var day=tools.arguments(read,raw);
            assertFalse(raw.has("targetPeriod"));
            assertEquals("2027-01-07", day.path("targetPeriod").path("from").asString());
            assertFalse(day.path("targetPeriod").has("until"));
            raw.put("until","2027-02-01");
            assertEquals("2027-02-01",tools.arguments(read,raw).path("targetPeriod").path("until").asString());
            assertTrue(tools.arguments(read,raw.putNull("targetPeriod")).isNull());
            assertTrue(tools.arguments(read,json.createObjectNode().put("until","2027-01-07")).isNull());
        }
    }
}
