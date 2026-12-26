package com.linkmind.conversation.web;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.conversation.RuntimeSettings;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.work.WorkTriggerMapper;
import com.linkmind.conversation.turn.Turn.WebSearch;
import com.linkmind.model.ModelCatalog.Protocol;
import com.linkmind.model.ModelCatalog.Settings;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class WebToolsTest {
    private final ObjectMapper json = new ObjectMapper();
    private final DeepSeekWeb web = new DeepSeekWeb(json, "test");
    private UUID authorizedTurn;
    private UUID delegatedTurn;
    private final ChannelMapper channels = (ChannelMapper) java.lang.reflect.Proxy.newProxyInstance(
            ChannelMapper.class.getClassLoader(), new Class<?>[]{ChannelMapper.class}, (proxy, method, args) ->
                    switch (method.getName()) {
                        case "searchAllowed" -> args[1].equals(authorizedTurn);
                        case "canDelegate" -> args[0].equals(delegatedTurn);
                        default -> throw new AssertionError(method.getName());
                    });
    private UUID researchWorker;
    private final WorkTriggerMapper triggers = (WorkTriggerMapper) java.lang.reflect.Proxy.newProxyInstance(
            WorkTriggerMapper.class.getClassLoader(), new Class<?>[]{WorkTriggerMapper.class}, (proxy, method, args) -> {
                if ("publicWeb".equals(method.getName())) return args[0].equals(researchWorker);
                throw new AssertionError(method.getName());
            });
    private final WebTools tools = new WebTools(web, null, null, json, channels,triggers);

    private AgentTool.Scope scope(String entry, WebSearch mode, boolean ownerChannel, boolean allowed, Protocol protocol) {
        var settings = new Settings("", 20, protocol, false, 5, 60, 3, null, null, null, null, List.of(),
                new RuntimeSettings.ReadLimits(4, 2));
        var turn = new Turn(UUID.randomUUID(), UUID.randomUUID(), "user", null, settings, null, mode);
        return new AgentTool.Scope(turn, entry, 1, ownerChannel, allowed, false);
    }

    @Test
    void declarationsRespectTurnAndAudience() {
        for (var protocol : List.of(Protocol.DEEPSEEK_CHAT, Protocol.OPENAI_RESPONSES)) {
            for (var entry : List.of("MAIN", "CHAT")) {
                for (var mode : List.of(WebSearch.AUTO, WebSearch.SEARCH)) {
                    var scope = scope(entry, mode, false, true, protocol);
                    assertEquals(List.of("web_search", "web_fetch"),
                            tools.tools(scope).stream().map(t -> t.definition().name()).toList());
                    assertEquals(mode == WebSearch.SEARCH, tools.instructions(scope, Optional.empty()).contains("explicitly"));
                }
            }
        }
        for (var denied : List.of(scope("MAIN", WebSearch.OFF, false, true, Protocol.DEEPSEEK_CHAT),
                scope("MAIN", null, false, true, Protocol.DEEPSEEK_CHAT),
                scope("MAIN", WebSearch.AUTO, true, true, Protocol.DEEPSEEK_CHAT),
                scope("CHAT", WebSearch.AUTO, false, false, Protocol.OPENAI_RESPONSES),
                scope("CHAT", WebSearch.AUTO, false, true, Protocol.COMPATIBLE_TEXT),
                scope("WORKER", WebSearch.SEARCH, false, true, Protocol.OPENAI_RESPONSES),
                scope("EXTERNAL", WebSearch.SEARCH, false, true, Protocol.OPENAI_RESPONSES)))
            assertTrue(tools.tools(denied).isEmpty());
        var missing = new WebTools(new DeepSeekWeb(json, " "), null, null, json, channels,triggers);
        assertTrue(missing.tools(scope("CHAT", WebSearch.SEARCH, false, true, Protocol.DEEPSEEK_CHAT)).isEmpty());
    }

    @Test
    void workerResearchRequiresTheSpecificCurrentDelegationAndAutomaticTurnMode() {
        for (var protocol:List.of(Protocol.DEEPSEEK_CHAT,Protocol.OPENAI_RESPONSES)) {
            var scoped=scope("WORKER",WebSearch.AUTO,false,true,protocol);
            assertTrue(tools.tools(scoped).isEmpty());
            researchWorker=scoped.conversationId();
            assertEquals(List.of("web_search","web_fetch"),tools.tools(scoped).stream()
                    .map(t->t.definition().name()).toList());
            assertTrue(tools.tools(scope("WORKER",WebSearch.AUTO,false,true,protocol)).isEmpty());
            researchWorker=null;
            assertTrue(tools.tools(scoped).isEmpty());
            var forced=scope("WORKER",WebSearch.SEARCH,false,true,protocol);
            researchWorker=forced.conversationId();
            assertTrue(tools.tools(forced).isEmpty());
        }
    }

    @Test
    void channelSearchRequiresCurrentEventAuthorityAndTurnOptIn() {
        for (boolean owner : List.of(true, false)) {
            var scope = scope(owner ? "MAIN" : "EXTERNAL", WebSearch.AUTO, owner, owner, Protocol.OPENAI_RESPONSES);
            authorizedTurn = scope.turn().turnId();
            assertEquals(2, tools.tools(scope).size());
            assertEquals(4, tools.tools(scope).getFirst().readPolicy().maxUses());
            assertTrue(tools.instructions(scope, Optional.empty()).contains("numbered titles"));
            authorizedTurn = null;
            assertTrue(tools.tools(scope).isEmpty());
        }
    }

    @Test
    void ownerFollowUpDefersResearchUntilTheAuthorizedTurn() {
        var request=scope("EXTERNAL", WebSearch.AUTO, false, false, Protocol.DEEPSEEK_CHAT);
        authorizedTurn=delegatedTurn=request.turn().turnId();
        assertTrue(tools.tools(request).isEmpty());
        assertEquals("",tools.instructions(request,Optional.empty()));
        var owner=scope("MAIN", WebSearch.AUTO, true, true, Protocol.DEEPSEEK_CHAT);
        authorizedTurn=owner.turn().turnId();
        assertEquals(2,tools.tools(owner).size());
    }

    @Test
    void onlyValidPublicSourcesReachTheReplyAndInternalTextStaysOffTheWire() {
        var result = web.decode(true, "public query", json.readTree("""
                {"results":[{"url":"javascript:alert(1)"},{"url":"http://127.0.0.1/path"},
                {"url":"https://user:password@example.org/x"},{"url":"https://example.org/path",
                "title":"Original","summary":"model only","snippet":"preview","site_name":"Example","date":null},
                {"url":"https://example.org/path","title":"Duplicate"}]}
                """));
        assertEquals("SUCCEEDED", result.state());
        assertEquals(1, result.receipt().path("sources").size());
        var display = WebTools.forDisplay("web_search", result.receipt());
        assertEquals("preview", display.at("/sources/0/snippet").asString());
        assertEquals("Example", display.at("/sources/0/site").asString());
        assertFalse(display.at("/sources/0").has("summary"));
        assertEquals("model only", result.receipt().at("/sources/0/summary").asString());
        var page = web.decode(false, "https://example.org", json.createObjectNode().put("content", "文".repeat(18000)));
        assertTrue(page.receipt().path("truncated").asBoolean());
        assertFalse(WebTools.forDisplay("web_fetch", page.receipt()).has("content"));
        assertTrue(page.receipt().has("content"));
    }

    @Test
    void changedQueryAndOrderAloneAreNotNewEvidence() {
        var data = json.readTree("""
                {"sources":[{"url":"https://example.org","summary":"one"},{"url":"https://example.net"}]}
                """);
        var changed = json.readTree("""
                {"query":"different","sources":[{"url":"https://example.net"},{"url":"https://example.org","summary":"one"}]}
                """);
        assertEquals(WebTools.evidence(data), WebTools.evidence(changed).reversed());
        var updated = json.readTree("""
                {"sources":[{"url":"https://example.org","summary":"two"}]}
                """);
        assertNotEquals(WebTools.evidence(data).getFirst(), WebTools.evidence(updated).getFirst());
    }

    @Test
    void failureEmptyAndCancellationAreDistinct() {
        assertEquals("SUCCEEDED", web.decode(true, "query", json.readTree("{\"results\":[]}")).state());
        assertEquals("WEB_INVALID_RESULT", web.decode(true, "query", json.readTree("{}")).reason());
        assertEquals("WEB_PAGE_UNAVAILABLE", web.decode(false, "url", json.readTree("{}")).reason());
        assertEquals("WEB_RATE_LIMITED", DeepSeekWeb.error(429));
        assertEquals("WEB_ACCOUNT_UNAVAILABLE", DeepSeekWeb.error(402));
        assertEquals("WEB_TIMEOUT", DeepSeekWeb.error(504));
        assertEquals("WEB_CANCELLED", web.execute(true, "query", 2000, () -> false).reason());
        assertEquals("https://api.deepseek.com/v1/tools/fetch", web.request(false, "https://example.org").uri().toString());
    }
}
