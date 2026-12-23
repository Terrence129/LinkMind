package com.linkmind.finance.result;

import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.finance.input.PrivateInputFixture;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.util.ReflectionUtils;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Two independent decisions: local file use and a Web-only observation scope. No external delivery. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_DATABASE_TESTS",matches="1")
@EnabledIfEnvironmentVariable(named="LINKMIND_DB_PORT",matches="[1-9][0-9]{3,4}")
class PrivateObservationDatabaseTest extends PrivateInputFixture {
    private static final String WORK="com.linkmind.conversation.work.";
    private final ObjectMapper json=new ObjectMapper();
    private final String watches="/api/conversations/"+conversation+"/observations";

    @Profile("private-input-fixture")
    static class Journal {
        @Bean TurnJournal journal(ConversationMapper db,ObjectMapper mapper) {
            return new TurnJournal(db,mapper,null,null,60);
        }
    }

    @Override protected void configure(AnnotationConfigWebApplicationContext web) throws Exception {
        web.register(Journal.class,Class.forName(WORK+"ObservationEvidence"),
                Class.forName(WORK+"WorkObservations"),Class.forName(WORK+"WorkScopeController"));
    }

    private UUID table(String amount,boolean observe,UUID prior) throws Exception {
        String body="""
                {"rows":[{"metric":"operatingCash","raw":"%s","unit":"money","currency":"CNY","scale":"1000",
                  "sign":"reported","decimals":1,"period":{"start":"2026-01-01","end":"2026-03-31","basis":"ytd",
                  "fiscalYear":2026,"zone":"Asia/Shanghai"},"taxonomy":"local","taxonomyVersion":"1","scope":"consolidated",
                  "attribution":"all","comparabilityId":"baseline","dimensions":{},"locator":"probe-secret"}]}
                """.formatted(amount);
        var data=new LinkedHashMap<String,Object>();
        data.put("format","json");
        data.put("contentBase64",Base64.getEncoder().encodeToString(body.getBytes(StandardCharsets.UTF_8)));
        if (prior!=null) data.put("seriesRef",prior);
        var ref=upload(json.writeValueAsString(Map.of("operationId",UUID.randomUUID(),"kind","filing","retention","saved",
                "data",data,"purposes",observe?List.of("display","calculate","observe"):List.of("display","calculate"))));
        confirm(ref);
        return ref;
    }

    private void poll() throws Exception {
        sql.update("UPDATE finance_followup SET next_due=now() WHERE owner_id=? AND ended_at IS NULL",owner);
        // Invoke W's actual scheduled poll, including Spring's transaction proxy. The service is package-local.
        var type=Class.forName(WORK+"WorkObservations");
        var method=type.getMethod("poll",String.class);
        ReflectionUtils.makeAccessible(method);
        ReflectionUtils.invokeMethod(method,context.getBean(type),owner);
    }

    private int count(String table) {
        return sql.queryForObject("SELECT count(*) FROM "+table+" WHERE owner_id=?",Integer.class,owner);
    }

    @Test void optInDoesNotSubscribeAndARevokedSourceStopsTheRealWorker() throws Exception {
        table("1.1",false,null);
        assertTrue(json.readTree(send(first,"GET",watches,"",200)).path("targets").isEmpty());
        var firstRef=table("11.5",true,null);
        assertEquals(0,count("work_scope_grant"));
        var page=json.readTree(send(first,"GET",watches,"",200));
        assertEquals(1,page.path("targets").size());
        assertTrue(page.path("active").isEmpty());
        var target=page.at("/targets/0");
        assertTrue(target.path("unit").isNull() || target.path("unit").isMissingNode());
        assertFalse(page.toString().contains(firstRef.toString()));
        send(stranger,"GET",watches,"",404);
        var other=UUID.randomUUID();
        sql.update("INSERT INTO conversation(id,owner_id,entry,title) VALUES(?,?,'CHAT','other')",other,owner);
        var elsewhere=send(first,"GET","/api/conversations/"+other+"/observations","",200);
        assertTrue(json.readTree(elsewhere).path("targets").isEmpty());
        var spec=json.createObjectNode().put("targetRef",target.path("targetRef").asString()).put("operator","CHANGE")
                .putNull("threshold").put("periods",1).put("cadence","DAILY").put("time","10:00").put("zone","UTC")
                .put("expiresAt",OffsetDateTime.now(ZoneOffset.UTC).plusDays(7).toString())
                .putNull("researchId").putNull("rev");
        var body=json.writeValueAsString(Map.of("operationId",UUID.randomUUID(),"confirmation","OBSERVE_PRIVATELY",
                "spec",spec));
        var watch=json.readTree(send(first,"POST",watches,body,200));
        var id=UUID.fromString(watch.path("workId").asString());
        assertEquals("WAITING",watch.path("state").asString());
        assertEquals(1,count("work_scope_grant"));
        assertEquals(0,count("finance_event"));
        var secondRef=table("12.3",true,firstRef);
        assertNotEquals(firstRef,secondRef);
        assertEquals(1,json.readTree(send(first,"GET",watches,"",200)).path("targets").size());
        poll();
        assertEquals(1,count("finance_event"));
        assertEquals("CANDIDATE",sql.queryForObject(
                "SELECT evidence->>'effect' FROM finance_event WHERE owner_id=? AND work_id=?",String.class,owner,id));
        assertTrue(json.readTree(send(first,"GET",watches,"",200)).at("/active/0/latest").asString().contains("待核实"));
        poll();
        assertEquals(1,count("finance_event"));
        send(first,"DELETE",path+"/"+secondRef,"",200);
        assertTrue(json.readTree(send(first,"GET",watches,"",200)).path("active").isEmpty());
        poll();
        assertEquals("WITHDRAWN",sql.queryForObject("SELECT state FROM delegated_work WHERE owner_id=? AND id=?",
                String.class,owner,id));
        assertEquals(0,sql.queryForObject("SELECT count(*) FROM work_scope_grant WHERE owner_id=? AND revoked_at IS NULL",
                Integer.class,owner));
        assertEquals(1,count("finance_event"));
        assertEquals(0,count("finance_model_dispatch"));
        assertEquals(0,count("finance_portfolio_position"));
    }
}
