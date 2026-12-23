package com.linkmind.finance.research;

import com.linkmind.agent.tool.AgentTool.Scope;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ResearchMethodTest {
    private final JsonMapper json = new JsonMapper();
    private final MethodLookup tool = new MethodLookup(json);
    private final Scope owner = new Scope(null, "CHAT", 1, false, true, false);

    @Test void onlyOneSelectedChapterAndNoFileOrNetworkParameters() {
        var list = tool.read(owner, json.createObjectNode().put("method", "index")).orElseThrow();
        assertEquals(6, list.size());
        for (var method : ResearchMethod.values()) {
            var page = tool.read(owner, json.createObjectNode().put("method", method.name())).orElseThrow();
            assertEquals(1, page.path("version").asInt());
            assertTrue(page.path("guidance").asString("").length() > 100);
            assertFalse(list.toString().contains(page.path("guidance").asString()));
        }
        for (var bad : List.of("../application.properties", "file:///private", "https://example.invalid"))
            assertTrue(tool.read(owner, json.createObjectNode().put("method", bad)).isEmpty());
        assertTrue(tool.read(owner, json.createObjectNode().put("method", "cash").put("owner", "other")).isEmpty());
        assertFalse(tool.retainReceipt());
    }

    @Test void onlyAllowedOwnerWebCanReadEvenWithForgedInvocation() {
        for (String entry : List.of("MAIN", "CHAT", "EXTERNAL", "WORKER", "OTHER"))
            for (boolean allowed : List.of(false, true))
                for (boolean ingress : List.of(false, true)) {
                    var scope = new Scope(null, entry, 3, ingress, allowed, false);
                    boolean expected = allowed && !ingress && List.of("MAIN", "CHAT").contains(entry);
                    assertEquals(expected, tool.available(scope));
                    assertEquals(expected, tool.read(scope, json.createObjectNode().put("method", "challenge")).isPresent());
                }
    }

    @Test void referencesDoNotSerializeTextOrPermissions() {
        UUID id = UUID.randomUUID();
        var rev = new Research(id, 2).head();
        assertThrows(IllegalArgumentException.class, () -> new Research.Rev(id, 0));
        assertThrows(IllegalArgumentException.class, () -> new Research.Result(rev, List.of(id, id)));
        var payload = new Research.Result(rev, List.of(UUID.randomUUID()));
        var encoded = json.writeValueAsString(payload);
        assertEquals(payload, json.readValue(encoded, Research.Result.class));
        assertEquals(2, json.readTree(encoded).size());
    }
}
