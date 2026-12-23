package com.linkmind.finance.data.source;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.conversation.turn.Turn;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import java.time.*;
import java.util.*;
import static com.linkmind.finance.data.source.SourceRequest.*;
import static org.junit.jupiter.api.Assertions.*;

class SourceRequestTest {
    private final ObjectMapper json=new ObjectMapper();
    private final Instant now=Instant.parse("2026-12-22T00:30:00Z");
    private SourceRequest request(String name,String body) {
        return parse(definitions(json).stream().filter(d->d.name().equals(name)).findFirst().orElseThrow(),
                json.readTree(body),now);
    }

    @Test void onlyOwnerWebSeesToolsAndNeverModelPayloads() {
        var tools=new SourceTools(null,null,null,null,null,null,null,null,null,null,json);
        var turn=new Turn(UUID.randomUUID(),UUID.randomUUID(),"fixture",null,null,null);
        for (String entry:List.of("MAIN","CHAT","WORKER","CHANNEL")) {
            for (boolean ingress:List.of(true,false)) for (boolean allowed:List.of(true,false)) {
                var list=tools.tools(new AgentTool.Scope(turn,entry,1,ingress,allowed,false));
                if (Set.of("MAIN","CHAT").contains(entry) && allowed && !ingress) {
                    assertEquals(List.of(IDENTITY,DATA,EVIDENCE),list.stream().map(t->t.definition().name()).toList());
                    assertTrue(list.stream().allMatch(t->t.policy()==AgentTool.Policy.DIRECT));
                } else assertTrue(list.isEmpty());
            }
        }
    }

    @Test void historicalRequestsCannotSilentlyAskForCurrentOrInventAnAnchor() {
        String daily="""
                {"subjects":["synthetic"],"market":"US","dataset":"daily","fields":["price"],"online":false,
                 "asOf":"2026-10-01T01:30:00Z","adjustment":"forward","anchor":"2026-09-30"}
                """;
        var r=request(DATA,daily);
        assertEquals(Query.Freshness.HISTORICAL,r.freshness());
        assertEquals(LocalDate.of(2026,9,30),r.period().end());
        for (String extra:List.of("\"freshness\":\"latest\"","\"end\":\"2026-10-01\"","\"owner\":\"other\"",
                "\"connection\":\"other\"","\"budget\":10","\"url\":\"https://example.invalid\""))
            assertThrows(RuntimeException.class,()->request(DATA,daily.replace("{","{"+extra+",")));
        assertThrows(RuntimeException.class,()->request(DATA,daily.replace("2026-09-30","2026-10-01")));
        assertThrows(RuntimeException.class,()->request(DATA,daily.replace("false","1")));
    }

    @Test void evidenceIsLocalAndAttachmentsRequireOneExactAccession() {
        String original="""
                {"subjects":["synthetic"],"market":"US","dataset":"filing","fields":["original"],"online":true,
                 "accession":"0000012345-26-000042","attachment":"exhibit.htm"}
                """;
        assertEquals("0000012345-26-000042:exhibit.htm",request(DATA,original).fields().getFirst().session());
        for (String bad:List.of("../other.xml","https://example.invalid/a.htm","a?b.htm","a.pdf","%2Fa.htm"))
            assertThrows(RuntimeException.class,()->request(DATA,original.replace("exhibit.htm",bad)));
        for (String bad:List.of("{\"url\":\"https://example.invalid\"}","{\"rightsRef\":1}",
                "{\"offset\":-1}","{\"limit\":1000}","{\"offset\":1.5}","{\"field\":{}}"))
            assertThrows(RuntimeException.class,()->request(EVIDENCE,bad));
        assertEquals(5,request(EVIDENCE,"{\"offset\":5,\"field\":\"Balance\"}").page().offset());
    }
}
