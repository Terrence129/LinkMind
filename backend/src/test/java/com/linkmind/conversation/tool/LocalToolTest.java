package com.linkmind.conversation.tool;

import com.linkmind.agent.tool.AgentTool.Outcome;
import com.linkmind.agent.tool.AgentTool.Scope;
import com.linkmind.agent.tool.AgentTool;
import com.linkmind.agent.tool.ToolRegistry;
import com.linkmind.conversation.context.ConversationContext;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.work.WorkSearch;
import com.linkmind.memory.MemoryService;
import com.linkmind.memory.PersonalContext;
import com.linkmind.model.ModelCatalog.Choice;
import com.linkmind.model.ModelCatalog.Settings;
import com.linkmind.model.ModelClient.Definition;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Optional;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class LocalToolTest {
    private final ObjectMapper json = new ObjectMapper();
    private final WorkSearch search = new WorkSearch(null, json);
    private final Scope main = scope("MAIN", false);

    private AgentTool.Scope scope(String entry, boolean ownerIngress) {
        Turn turn = new Turn(UUID.randomUUID(), UUID.randomUUID(), "owner", null,
                new Settings("", 20, com.linkmind.model.ModelCatalog.Protocol.OPENAI_RESPONSES, false, 2, 60), null);
        return new AgentTool.Scope(turn, entry, 7, ownerIngress, true, false);
    }

    @Test void onlyExactDeclarationsInTheCurrentAudienceResolve() {
        var provider = ToolExecution.localCapabilities(List.of(search), null);
        var registry = new ToolRegistry(List.of(provider));
        var owner = scope("MAIN", false);
        var snapshot = registry.snapshot(owner);
        var original = search.definition();
        assertEquals(List.of(original), snapshot.definitions());
        assertTrue(snapshot.declared(original.name(), snapshot.definitions()).isPresent());
        assertThrows(IllegalStateException.class, () -> new ToolRegistry(List.of(provider, provider)).snapshot(owner));
        for (String entry : List.of("CHAT", "WORKER", "EXTERNAL")) {
            var other = registry.snapshot(scope(entry, false));
            assertTrue(other.definitions().isEmpty());
            assertTrue(other.declared(original.name(), List.of(original)).isEmpty());
        }
        for (var changed : List.of(
                new Definition(original.name(), original.description(), original.parameters(), original.version() + 1),
                new Definition(original.name(), original.description(), json.createObjectNode(), original.version()),
                new Definition("unknown", original.description(), original.parameters(), original.version()))) {
            assertTrue(snapshot.declared(original.name(), List.of(changed)).isEmpty());
        }
    }

    @Test void aNewSourceContributesOnlyToTheAudienceItSupports() {
        String marker = UUID.randomUUID().toString();
        ConversationContext.Source provider = (scope, worker) -> "EXTERNAL".equals(scope.entry()) ? marker : "";
        var sources = new ConversationContext(List.of(provider), voices(), null, json);
        var empty = new ToolRegistry(List.of()).snapshot(scope("EXTERNAL", false));
        var group = sources.capture(scope("EXTERNAL", false), Optional.empty(), empty);
        assertEquals(marker, group.instructions().get(1).content());
        assertEquals(PersonalContext.EMPTY, group.background());
        assertEquals(1, sources.capture(scope("WORKER", false), Optional.empty(), empty).instructions().size());
    }

    @Test void onlyTheOwnersOwnChatsUseUnapprovedStyleNotes() {
        var sources = new ConversationContext(List.of(), voices(), null, json);
        var empty = new ToolRegistry(List.of()).snapshot(scope("EXTERNAL", false));
        for (String entry : List.of("WORKER", "EXTERNAL")) {
            String voice = sources.capture(scope(entry, false), Optional.empty(), empty).instructions().getFirst().content();
            assertTrue(voice.contains("approved-note") && !voice.contains("private-note"));
        }
        String own = sources.capture(scope("MAIN", false), Optional.empty(), empty).instructions().getFirst().content();
        assertTrue(own.contains("private-note"));
    }

    private MemoryService voices() {
        return new MemoryService(null, json, "") {
            @Override public PersonalContext voice(String owner, boolean shared) {
                var approved = new PersonalContext.Fact(UUID.randomUUID(), 1, "approved-note");
                return new PersonalContext(shared ? List.of(approved)
                        : List.of(approved, new PersonalContext.Fact(UUID.randomUUID(), 1, "private-note")));
            }
            @Override public PersonalContext background(String owner) { return PersonalContext.EMPTY; }
        };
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
            public Outcome execute(Scope scope, Turn work, int step, UUID id, JsonNode args) {
                throw new AssertionError("Registration must never execute the tool");
            }
        }
        var save = new Save();
        var provider = ToolExecution.localCapabilities(List.of(save), null);
        var registry = new ToolRegistry(List.of(provider));
        var snapshot = registry.snapshot(scope("MAIN", false));
        var declared = snapshot.definitions();
        var bound = snapshot.declared("save", declared).orElseThrow();
        assertSame(AgentTool.Policy.ALONE, bound.policy());
        assertSame(bound, snapshot.declared("save", declared).orElseThrow());
        assertTrue(registry.snapshot(scope("MAIN", true)).declared("save", declared).isEmpty());
        assertTrue(registry.snapshot(scope("CHAT", false)).declared("save", declared).isEmpty());
        var replacement = ToolExecution.localCapabilities(List.of(new Save()), null);
        assertThrows(IllegalStateException.class, () -> new ToolRegistry(List.of(provider, replacement)).snapshot(scope("MAIN",false)));
    }

    @Test void profileUsesTheTrustedTurnModelAndExcludesWorkers() {
        var profile = new AgentProfile.Lookup(json, null);
        var choice = new Choice("provider", "selected");
        var owner = new Scope(new Turn(UUID.randomUUID(), main.conversationId(), "owner", choice, main.turn().settings(), null), "MAIN", 7, false, true, false);
        var args = json.createObjectNode().put("section", "current_model");
        assertEquals("selected", profile.read(owner, args).orElseThrow().at("/currentModel/id").asString());
        assertTrue(profile.read(owner, args.put("model", "spoof")).isEmpty());
        assertFalse(profile.available(scope("WORKER", false)));
    }
}
