package com.linkmind.conversation;

import com.linkmind.action.RoomTools.Outcome;
import com.linkmind.conversation.ConversationStore.Work;
import com.linkmind.conversation.LocalTool.Scope;
import com.linkmind.model.ModelCatalog.Choice;
import com.linkmind.model.ModelClient.Definition;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class LocalToolRegistryTest {
    private final ObjectMapper json = new ObjectMapper();
    private final WorkSearch search = new WorkSearch(null, json);
    private final LocalToolRegistry registry = new LocalToolRegistry(List.of(search));
    private final Scope main = new Scope("owner", UUID.randomUUID(), "MAIN", 7, null, false);

    @Test void onlyExactDeclarationsInTheCurrentAudienceResolve() {
        var definitions = new ArrayList<Definition>();
        registry.declare(main, definitions);
        var original = search.definition();
        assertEquals(List.of(original), definitions);
        assertTrue(registry.admits(main, search, definitions));
        assertThrows(IllegalStateException.class, () -> registry.declare(main, definitions));
        assertThrows(IllegalStateException.class, () -> new LocalToolRegistry(List.of(search, search)));
        for (String entry : List.of("CHAT", "WORKER", "WECHAT")) {
            var other = new Scope(main.owner(), UUID.randomUUID(), entry, main.grantVersion(), null, false);
            definitions.clear();
            registry.declare(other, definitions);
            assertTrue(definitions.isEmpty());
            assertFalse(registry.admits(other, search, List.of(original)));
        }
        for (var changed : List.of(
                new Definition(original.name(), original.description(), original.parameters(), original.version() + 1),
                new Definition(original.name(), original.description(), json.createObjectNode(), original.version()),
                new Definition("unknown", original.description(), original.parameters(), original.version()))) {
            assertFalse(registry.admits(main, search, List.of(changed)));
        }
    }

    @Test void searchDoesNotAcceptScopeOrInvalidOffsetsFromModel() {
        for (String raw : List.of("{}", "{\"query\":\"\",\"offset\":-1}",
                "{\"query\":\"\",\"offset\":1.5}", "{\"query\":\"\",\"offset\":0,\"owner\":\"other\"}")) {
            assertTrue(search.read(main, json.readTree(raw)).isEmpty());
        }
    }

    @Test void writeDeclarationCannotCrossAnAudienceOrBeReplacedByAnotherHandler() {
        class Save implements LocalTool {
            public Definition definition() { return new Definition("save", "", json.createObjectNode(), 1); }
            public Definition definition(Scope scope) {
                return new Definition("save", "", json.createObjectNode().put("entry", scope.entry()), 1);
            }
            public boolean available(Scope scope) { return scope.webOwner(); }
            public Outcome execute(Scope scope, Work work, int step, UUID id, JsonNode args) {
                throw new AssertionError("Registration must never execute the tool");
            }
        }
        var save = new Save();
        var tools = new LocalToolRegistry(List.of(save));
        var declared = new ArrayList<Definition>();
        tools.declare(main, declared);
        assertTrue(tools.admits(main, save, declared));
        assertFalse(tools.admits(main, new Save(), declared));
        assertFalse(tools.admits(new Scope("owner", main.conversationId(), "MAIN", 7, null, true), save, declared));
        assertFalse(tools.admits(new Scope("owner", UUID.randomUUID(), "CHAT", 7, null, false), save, declared));
    }

    @Test void profileUsesTheTrustedTurnModelAndExcludesWorkers() {
        var profile = new AgentProfile.Lookup(json, null);
        var choice = new Choice("provider", "selected");
        var owner = new Scope("owner", main.conversationId(), "MAIN", 7, choice, false);
        var args = json.createObjectNode().put("section", "current_model");
        assertEquals("selected", profile.read(owner, args).orElseThrow().at("/currentModel/id").asString());
        assertTrue(profile.read(owner, args.put("model", "spoof")).isEmpty());
        assertFalse(profile.available(new Scope("owner", UUID.randomUUID(), "WORKER", 7, choice, false)));
    }
}
