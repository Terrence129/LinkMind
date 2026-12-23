package com.linkmind.finance.research;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.conversation.assistant.Origin;
import com.linkmind.finance.research.Research.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ResearchRequestTest {
    private final ObjectMapper json = new ObjectMapper();
    private final Origin origin = new Origin("fixture",UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),
            "a".repeat(64),UUID.randomUUID(),1,null,null,1,"OWNER_WEB");

    private ObjectNode draft() {
        return (ObjectNode)json.readTree("""
                {"expectedHead":0,"subject":"合成公司","asOf":"2024-03-10T00:00:00Z","view":"public",
                 "method":"challenge","change":"给判断增加反例","claims":[{"kind":"hypothesis","text":"回款可能放慢",
                 "horizon":"两年","state":"pending","nextCheck":"2024-06-01","alternatives":["交货时点改变"],
                 "invalidation":"账龄没有变动","evidence":[{"role":"gap","gap":"缺少应收账龄"}]}]}
                """);
    }

    private ResearchArchive.Edit parse(ObjectNode input) {
        return ResearchRequest.edit(input,origin,List.of(),()->fail("No private material was requested"));
    }

    @Test void definitionsOnPersonalWebOnly() {
        var tools = new ResearchTools(null,null,null,null,null,null,null,null,json);
        assertEquals(List.of("read_research","save_research"),tools.tools(new AgentTool.Scope(null,"MAIN",1,false,true,false))
                .stream().map(t -> t.definition().name()).toList());
        assertTrue(tools.tools(new AgentTool.Scope(null,"CHAT",1,true,true,false)).isEmpty());
        for (var entry : List.of("EXTERNAL","WORKER","GROUP"))
            assertTrue(tools.tools(new AgentTool.Scope(null,entry,1,false,true,false)).isEmpty());
        assertTrue(tools.tools(new AgentTool.Scope(null,"CHAT",1,false,false,false)).isEmpty());
    }

    @Test void authorshipAndAssumptionsNeverParsedFromProvider() {
        var claim = parse(draft()).claims().getFirst();
        assertEquals(Author.assistant,claim.author());
        assertEquals(State.pending,claim.state());
        var args = draft();
        var item = (ObjectNode)args.at("/claims/0");
        item.put("author","user");
        assertThrows(IllegalArgumentException.class,()->parse(args));
        item.remove("author");
        item.put("quoteOwner",true);
        assertEquals(origin.messageId(),parse(args).claims().getFirst().quotation().messageId());
        item.put("state","refuted");
        assertThrows(IllegalArgumentException.class,()->parse(args));
        item.put("state","supported");
        assertThrows(IllegalArgumentException.class,()->parse(args));
        assertThrows(IllegalArgumentException.class,()->parse(draft().put("owner","untrusted")));
        assertThrows(IllegalArgumentException.class,()->parse(draft().put("expectedHead","0")));
    }

    @Test void strictLookupsDoNotInferTheNewestVersion() {
        var request = json.createObjectNode().put("researchId",UUID.randomUUID().toString()).put("rev",1);
        assertEquals(1,ResearchRequest.lookup(request).rev());
        assertThrows(IllegalArgumentException.class,()->ResearchRequest.lookup(request.put("asOf","2024-01-01T00:00:00Z")));
        assertThrows(IllegalArgumentException.class,()->ResearchRequest.lookup(json.createObjectNode().put("rev",2)));
        assertThrows(IllegalArgumentException.class,()->ResearchRequest.lookup(json.createObjectNode().put("offset",1.5)));
    }

    @Test void aCycleOrAnUnavailableCounterArgumentIsNotEvidence() {
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        var args = draft();
        var items = (tools.jackson.databind.node.ArrayNode)args.get("claims");
        var a = (ObjectNode)items.get(0);
        a.put("id",first.toString());
        var b = a.deepCopy().put("id",second.toString());
        a.withArray("evidence").addObject().put("role","challenge").put("claim",second.toString());
        assertThrows(IllegalArgumentException.class,()->parse(args));
        b.withArray("evidence").addObject().put("role","challenge").put("claim",first.toString());
        items.add(b);
        assertThrows(IllegalArgumentException.class,()->parse(args));
    }

    @Test void freezeAnExplicitProbabilityAndReadPriorRecordsWithoutInventingOne() {
        var args = draft();
        var metric = UUID.randomUUID().toString();
        var observations = args.withArray("claims");
        var hypothesis = (ObjectNode)observations.get(0);
        hypothesis.withArray("evidence").addObject().put("role","support").put("claim",metric);
        var assumption = hypothesis.putObject("test").put("metric",metric).put("invalidIf","below")
                .put("threshold","80").put("end","2024-05-31").put("invalidProbability","0.25");
        observations.addObject().put("kind","fact").put("id",metric).putArray("evidence")
                .addObject().put("role","support").putObject("fact")
                .put("documentId",UUID.randomUUID().toString()).put("rev",1).put("factKey","cash").put("mappingVersion","v1");
        var claim = parse(args).claims().getFirst();
        assertEquals("0.25",claim.test().invalidProbability());
        assertEquals(claim,json.readValue(json.writeValueAsString(claim),Claim.class));
        var old = (ObjectNode)json.valueToTree(claim);
        ((ObjectNode)old.get("test")).remove("invalidProbability");
        assertNull(json.readValue(json.writeValueAsString(old),Claim.class).test().invalidProbability());
        assumption.put("invalidProbability",0.25);
        assertThrows(IllegalArgumentException.class,()->parse(args));
    }

    @Test void patchRetainsUnaffectedCounterexamples() {
        var prior = parse(draft()).claims();
        var append = draft().put("expectedHead",2).put("researchId",UUID.randomUUID().toString());
        var item = (ObjectNode)append.at("/claims/0");
        item.put("text","另一种可能是应收转让");
        var edit = ResearchRequest.edit(append,origin,prior,List::of);
        assertEquals(2,edit.claims().size());
        assertEquals(prior.getFirst(),edit.claims().getFirst());
        assertEquals(List.of(edit.claims().getLast().id()),Claim.changes(prior,edit.claims()));
    }
}
