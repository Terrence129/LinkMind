package com.linkmind.conversation.tool;

import com.linkmind.model.ModelCatalog.Choice;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;

class AgentProfileTest {
    private final ObjectMapper json = new ObjectMapper();
    private final Choice model = new Choice("OpenAI", "test-model");

    @Test
    void readsOnePublicTopicAndPreservesTheOriginalText() {
        var profile = new AgentProfile();
        var result = profile.read(json, json.readTree("""
                {"section":"historical_analogy"}
                """), false, model).orElseThrow();
        assertTrue(result.path("content").asString().contains(
                "核心假设：Agent 可能将人类的意图直接连接到可授权、可验证的行动。"));
        assertFalse(result.has("currentModel"));
        assertEquals("identity", profile.read(json, json.readTree("{}"), false, model)
                .orElseThrow().path("section").asString());
    }

    @Test
    void limitsOwnerTopicsInBothSchemaAndExecution() {
        var profile = new AgentProfile("""
                ## identity
                <!-- audience: public -->
                Public
                ## private_topic
                <!-- audience: owner -->
                Owner content
                """);
        assertFalse(profile.definition(json, false).parameters().toString().contains("private_topic"));
        assertTrue(profile.definition(json, true).parameters().toString().contains("private_topic"));
        var request = json.readTree("""
                {"section":"private_topic"}
                """);
        assertEquals("NOT_AVAILABLE", profile.read(json, request, false, model)
                .orElseThrow().path("status").asString());
        assertEquals("Owner content", profile.read(json, request, true, model)
                .orElseThrow().path("content").asString());
        assertThrows(IllegalArgumentException.class, () -> new AgentProfile("## identity\nPublic"));
    }

    @Test
    void usesTheCurrentTurnModelAndValidatesArguments() {
        var profile = new AgentProfile();
        var choice = profile.read(json, json.readTree("""
                {"section":"current_model"}
                """), false, model).orElseThrow().path("currentModel");
        assertEquals("OpenAI", choice.path("provider").asString());
        assertEquals("test-model", choice.path("id").asString());
        assertTrue(profile.read(json, json.readTree("""
                {"section":["identity"]}
                """), false, model).isEmpty());
    }
}
