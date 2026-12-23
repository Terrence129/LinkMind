package com.linkmind.finance.input;

import com.linkmind.account.AccountAccess;
import com.linkmind.agent.tool.AgentTool;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.finance.data.source.SourceRights;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.Executors;

import static com.linkmind.finance.input.PrivateImport.JSON;

import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_DATABASE_TESTS",matches="1")
@EnabledIfEnvironmentVariable(named="LINKMIND_DB_PORT",matches="[1-9][0-9]{3,4}")
class PrivateInputDatabaseTest extends PrivateInputFixture {
    @Test void memoryNeverPersistsContentAndIsScopedToTheOriginalLogin() throws Exception {
        String request=upload(false);
        var id=upload(request);
        assertEquals(id,upload(request));
        send(first,"POST",path,request.replace("10.000000001","10"),409);
        send(stranger,"GET",path+"/"+id,"",404);
        send(second,"GET",path+"/"+id,"",404);
        confirm(id);
        var scope=bind(id);
        var value=inputs.bound(scope).getFirst();
        assertFalse(value.saved());
        assertEquals(new BigDecimal("10.000000001"),value.portfolio().positions().getFirst().quantity());
        assertEquals(0,count(id,"finance_private_input","id"));
        assertEquals(0,count(id,"finance_portfolio_position","portfolio_version"));
        assertEquals(0,count(id,"finance_private_observation","input_id"));
        assertEquals(0,count(id,"finance_private_binding","input_id"));
        assertEquals(0,count(id,"finance_private_binding","slot"));
        assertEquals(0,sql.queryForObject("SELECT count(*) FROM finance_rights WHERE policy::text LIKE ?",Integer.class,"%"+id+"%"));
        assertTrue(inputs.bound(new AgentTool.Scope(scope.turn(),"CHAT",1,true,true,false)).isEmpty());
        assertTrue(inputs.bound(new AgentTool.Scope(scope.turn(),"WORKER",1,false,true,false)).isEmpty());
        assertThrows(ResponseStatusException.class,() -> inputs.read(owner,conversation,id,"other","display"));
        assertThrows(ResponseStatusException.class,() -> inputs.read(owner,conversation,id,null,"export"));
        assertEquals(2,inputs.hide(owner,conversation,id,null));
        assertEquals(2,inputs.bound(scope).getFirst().privacyEpoch());
        var fresh=new PrivateInputs(context.getBean(AccountAccess.class),context.getBean(PrivateMapper.class),
                context.getBean(SourceRights.class),context.getBean(ConversationSchema.class),context.getBean(PlatformTransactionManager.class),
                context.getBean(PrivateFilings.class));
        assertThrows(ResponseStatusException.class,() -> fresh.bound(scope));
        send(first,"DELETE",path+"/"+id,"",200);
        assertThrows(ResponseStatusException.class,() -> inputs.bound(scope));
    }

    @Test void savedSnapshotSurvivesRestartWithExactUnitsAndRevocationRemovesRows() throws Exception {
        var request=upload(true).replace("\"display\"","\"display\",\"export\"").replace("\"positions\":[","""
                "ledger":[{"kind":"opening","at":"2026-06-09T00:00:00Z","amount":"1900","currency":"CNY"}],
                "positions":[""");
        var id=upload(request);
        assertEquals(0,count(id,"finance_portfolio_position","portfolio_version"));
        confirm(id);
        var scope=bind(id);
        send(second,"GET",path+"/"+id,"",200);
        send(stranger,"GET",path+"/"+id,"",404);
        assertEquals(2,count(id,"finance_portfolio_position","portfolio_version"));
        assertEquals(2,count(id,"finance_private_observation","input_id"));
        assertEquals(1,count(id,"finance_portfolio_supplement","portfolio_version"));
        var fresh=new PrivateInputs(context.getBean(AccountAccess.class),context.getBean(PrivateMapper.class),
                context.getBean(SourceRights.class),context.getBean(ConversationSchema.class),context.getBean(PlatformTransactionManager.class),
                context.getBean(PrivateFilings.class));
        var value=fresh.bound(scope).getFirst();
        assertTrue(value.saved());
        assertEquals(new BigDecimal("0.9000000000000000001"),value.market().fx().getFirst().rate());
        assertEquals(new BigDecimal("10.000000001"),value.portfolio().positions().getFirst().quantity());
        assertEquals(new BigDecimal("1900"),value.portfolio().ledger().getFirst().amount());
        assertEquals(2,inputs.hide(owner,conversation,id,null));
        assertEquals(2,fresh.read(owner,conversation,id,null,"export").privacyEpoch());
        sql.update("UPDATE finance_rights SET revoked_at=now() WHERE id=?",value.rightsRef());
        assertThrows(ResponseStatusException.class,() -> inputs.bound(scope));
        send(first,"DELETE",path+"/"+id,"",200);
        assertEquals(0,count(id,"finance_portfolio_position","portfolio_version"));
        assertEquals(0,count(id,"finance_private_observation","input_id"));
        assertEquals(0,count(id,"finance_portfolio_supplement","portfolio_version"));
        send(first,"POST",path,request,409);
    }

    @Test void cancelAndPreResolverMultipartRejection() throws Exception {
        String request=upload(false);
        var id=upload(request);
        send(first,"DELETE",path+"/"+id,"",200);
        send(first,"GET",path+"/"+id,"",404);
        send(first,"POST",path,request,409);
        var multipart=HttpRequest.newBuilder(URI.create(host+path)).header("Origin",ORIGIN)
                .header("Content-Type","multipart/form-data; boundary=x")
                .POST(HttpRequest.BodyPublishers.ofString("--x\r\nContent-Disposition: form-data; name=probe-secret\r\n--x--")).build();
        assertEquals(415,first.send(multipart,HttpResponse.BodyHandlers.discarding()).statusCode());
        var hostile=HttpRequest.newBuilder(URI.create(host+path)).header("Origin","https://example.invalid")
                .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(upload(false))).build();
        assertEquals(403,first.send(hostile,HttpResponse.BodyHandlers.discarding()).statusCode());
        try (var files=Files.walk(root)) {
            for (var file:files.filter(Files::isRegularFile).toList())
                assertFalse(new String(Files.readAllBytes(file),java.nio.charset.StandardCharsets.ISO_8859_1).contains("probe-secret"));
        }
    }

    @Test void concurrentRedeliveryIssuesOneGrantAndOneSavedVersion() throws Exception {
        var upload=upload(true);
        try (var threads=Executors.newVirtualThreadPerTaskExecutor()) {
            var attempts=new ArrayList<java.util.concurrent.Future<UUID>>();
            for (int i=0;i<4;i++) attempts.add(threads.submit(() -> upload(upload)));
            var ref=attempts.getFirst().get();
            for (var attempt:attempts) assertEquals(ref,attempt.get());
            var body=JSON.writeValueAsString(new PrivateInput.Confirm(UUID.randomUUID(),1));
            var confirmations=new ArrayList<java.util.concurrent.Future<String>>();
            for (int i=0;i<4;i++) confirmations.add(threads.submit(() ->
                    send(first,"POST",path+"/"+ref+"/confirm",body,200)));
            for (var result:confirmations) assertEquals(confirmations.getFirst().get(),result.get());
            assertEquals(1,count(ref,"finance_private_input","id"));
            assertEquals(2,count(ref,"finance_portfolio_position","portfolio_version"));
            assertEquals(1,sql.queryForObject("SELECT count(*) FROM finance_rights WHERE policy->>'basis'=?",
                    Integer.class,"input:"+ref));
            send(first,"DELETE",path+"/"+ref,"",200);
        }
    }

    @Test void logoutAndChangedQueueRevisionInvalidateSessions() throws Exception {
        var ref=upload(upload(false));
        confirm(ref);
        var scope=bind(ref);
        assertFalse(inputs.bound(scope).isEmpty());
        var message=sql.queryForObject("SELECT id FROM conversation_message WHERE turn_id=?",UUID.class,scope.turn().turnId());
        inputs.checkOrigin(owner,conversation,ref,message);
        assertThrows(ResponseStatusException.class,() -> inputs.checkOrigin(owner,conversation,ref,UUID.randomUUID()));
        sql.update("UPDATE conversation_message SET text='changed' WHERE turn_id=?",scope.turn().turnId());
        assertTrue(inputs.bound(scope).isEmpty());
        assertThrows(ResponseStatusException.class,() -> inputs.checkOrigin(owner,conversation,ref,message));
        assertThrows(ResponseStatusException.class,() -> inputs.read(owner,conversation,ref,null,"display"));
        send(first,"POST","/api/session/logout","",204);
        try {
            send(first,"GET",path+"/"+ref,"",401);
            inputs.expire();
        } finally {
            send(first,"POST","/api/session",credentials,200);
        }
        send(first,"GET",path+"/"+ref,"",404);
    }

    private String filing(boolean save,String format,String content) {
        return JSON.writeValueAsString(Map.of("operationId",UUID.randomUUID(),"kind","filing",
                "retention",save ? "saved":"memory","purposes",List.of("display","calculate"),
                "data",Map.of("format",format,"contentBase64",Base64.getEncoder().encodeToString(
                        content.getBytes(java.nio.charset.StandardCharsets.UTF_8)))));
    }

    @Test void ownerTablesKeepTheirOriginAndDoNotTurnIntoAuditedFacts() throws Exception {
        String table="""
                {"rows":[{"metric":"operatingCash","raw":"11.5","unit":"money","currency":"CNY","scale":"1000",
                  "sign":"reported","decimals":1,"period":{"start":"2026-01-01","end":"2026-03-31","basis":"ytd",
                  "fiscalYear":2026,"zone":"Asia/Shanghai"},"taxonomy":"local","taxonomyVersion":"1","scope":"consolidated",
                  "attribution":"all","comparabilityId":"baseline","dimensions":{},"locator":"probe-secret"}]}
                """;
        for (var save:List.of(false,true)) {
            var ref=upload(filing(save,"json",table));
            confirm(ref);
            assertThrows(ResponseStatusException.class,() -> inputs.facts(owner,conversation,ref,null,"calculate"));
            var scope=bind(ref);
            var material=inputs.bound(scope).getFirst();
            var facts=inputs.facts(scope);
            assertEquals(1,facts.size());
            var fact=facts.getFirst();
            assertEquals(ref,fact.ref().documentId());
            assertEquals(material.rightsRef(),fact.rightsRef());
            assertTrue(fact.time().privateImport());
            assertEquals(0,new BigDecimal("11500").compareTo(new BigDecimal(fact.value())));
            assertFalse(fact.quality().verified());
            assertEquals(facts,inputs.facts(owner,conversation,ref,null,"calculate"));
            assertThrows(ResponseStatusException.class,() -> inputs.facts(owner,conversation,ref,null,"export"));
            assertEquals(save ? 1 : 0,count(ref,"finance_fact","document_id"));
            if (!save) {
                assertEquals(0,sql.queryForObject("SELECT count(*) FROM finance_rights WHERE policy::text LIKE '%probe-secret%'",
                        Integer.class));
                assertEquals(0,count(ref,"finance_private_input","id"));
            }
            send(first,"DELETE",path+"/"+ref,"",200);
            assertThrows(ResponseStatusException.class,() -> inputs.facts(owner,conversation,ref,null,"calculate"));
            assertEquals(0,count(ref,"finance_fact","document_id"));
            end();
        }
        send(first,"POST",path,filing(false,"pdf","%PDF-probe-secret"),422);
        send(first,"POST",path,filing(false,"ixbrl","<probe-secret/>"),422);
        send(first,"POST",path,filing(false,"json",table.replace("rows","audited")),422);
    }
}
