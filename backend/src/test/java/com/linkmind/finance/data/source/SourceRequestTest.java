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

    private SourceTools sources(boolean local,boolean fx) {
        var db=(RightsMapper)java.lang.reflect.Proxy.newProxyInstance(RightsMapper.class.getClassLoader(),
                new Class<?>[]{RightsMapper.class},(proxy,method,args)->switch (method.getName()) {
                    case "hasIdentities" -> local;
                    case "sources" -> fx ? Collections.singletonList(null) : List.of();
                    default -> throw new AssertionError(method);
                });
        return new SourceTools(null,null,null,null,null,null,null,new SourceRights(db,json),null,null,json);
    }

    @Test void emptyIdentityStoreDoesNotAdvertiseAnUnusableTerminalLookup() {
        var scope=new AgentTool.Scope(new Turn(UUID.randomUUID(),UUID.randomUUID(),"fixture",null,null,null),
                "CHAT",1,false,true,false);
        assertEquals(List.of(EVIDENCE),sources(false,false).tools(scope).stream().map(t->t.definition().name()).toList());
        assertEquals(List.of(DATA,EVIDENCE),sources(false,true).tools(scope).stream().map(t->t.definition().name()).toList());
    }

    @Test void onlyOwnerWebSeesToolsAndNeverModelPayloads() {
        var tools=sources(true,false);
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
