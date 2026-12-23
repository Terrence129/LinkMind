package com.linkmind.finance.input;

import com.linkmind.Sha256;
import com.linkmind.account.AccountAccess;
import com.linkmind.agent.tool.AgentTool;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.finance.data.evidence.Fact;
import com.linkmind.finance.data.source.Access;
import com.linkmind.finance.data.source.RightsMapper;
import com.linkmind.finance.data.source.SourceRights;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Executors;

import static com.linkmind.finance.input.PrivateImport.JSON;

import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_DATABASE_TESTS",matches="1")
@EnabledIfEnvironmentVariable(named="LINKMIND_DB_PORT",matches="[1-9][0-9]{3,4}")
class PrivateInputDatabaseTest extends PrivateInputFixture {
    @Override protected void configure(AnnotationConfigWebApplicationContext web) {
        web.register(com.linkmind.health.HealthController.class);
    }

    private void whileDatabaseMissing() throws Exception {
        var data=(DriverManagerDataSource)context.getBean(javax.sql.DataSource.class);
        var current=data.getUrl();
        try {
            // Keep the isolated test server running. This database does not exist on it.
            data.setUrl(current.replace("/linkmind_demo?", "/missing_"+namespace+"?"));
            assertEquals("down",JSON.readTree(send(first,"GET","/api/health","",503)).path("status").asString());
            assertDoesNotThrow(inputs::expire);
        } finally {
            data.setUrl(current);
        }
    }

    @Override protected void beforeMigration() throws Exception {
        var schema=context.getBean(ConversationSchema.class);
        assertFalse(schema.isReady());
        whileDatabaseMissing();
        // The service can accept a connection again, but the schema is still empty.
        assertDoesNotThrow(inputs::expire);
        assertFalse(schema.isReady());
    }

    @Test void cleanupResumesAfterColdStartAndALaterDatabaseOutage() throws Exception {
        assertTrue(context.getBean(ConversationSchema.class).isReady());
        var id=upload(upload(true));
        confirm(id);
        sql.update("UPDATE finance_rights SET revoked_at=now() WHERE id=(SELECT rights_ref FROM finance_private_input WHERE id=?)",id);
        whileDatabaseMissing();
        assertEquals(2,count(id,"finance_portfolio_position","portfolio_version"));
        assertEquals("up",JSON.readTree(send(first,"GET","/api/health","",200)).path("status").asString());
        inputs.expire();
        assertEquals(0,count(id,"finance_portfolio_position","portfolio_version"));
        inputs.expire();
        assertEquals(0,count(id,"finance_portfolio_position","portfolio_version"));
    }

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

    private static String device(HttpClient client) {
        return ((CookieManager)client.cookieHandler().orElseThrow()).getCookieStore().getCookies().stream()
                .filter(cookie -> "JSESSIONID".equals(cookie.getName()))
                .map(cookie -> Sha256.hex(cookie.getValue())).findFirst().orElseThrow();
    }

    @Test void refreshOnlySeesLaterConfirmedVersionsAccessibleOnThisLogin() throws Exception {
        var base=upload(upload(true));
        confirm(base);
        var scope=bind(base);
        var local=upload(upload(false));
        assertFalse(inputs.newerPortfolio(owner,conversation,base,device(first)));
        confirm(local);
        assertTrue(inputs.newerPortfolio(owner,conversation,base,device(first)));
        assertFalse(inputs.newerPortfolio(owner,conversation,base,device(second)));
        assertFalse(inputs.newerPortfolio(owner,conversation,base,null));
        send(first,"DELETE",path+"/"+local,"",200);
        assertFalse(inputs.newerPortfolio(owner,conversation,base,device(first)));
        var saved=upload(upload(true));
        confirm(saved);
        assertTrue(inputs.newerPortfolio(owner,conversation,base,device(second)));
        assertEquals(base,inputs.bound(scope).getFirst().portfolio().portfolioVersion());
        sql.update("UPDATE finance_rights SET revoked_at=now() WHERE id=(SELECT rights_ref FROM finance_private_input WHERE id=?)",saved);
        assertFalse(inputs.newerPortfolio(owner,conversation,base,device(first)));
        inputs.expire();
        assertEquals(0,count(saved,"finance_portfolio_position","portfolio_version"));
        send(first,"DELETE",path+"/"+base,"",200);
        assertThrows(ResponseStatusException.class,() -> inputs.newerPortfolio(owner,conversation,base,device(first)));
    }

    private UUID followUp(HttpClient client,UUID turn) throws Exception {
        var message=UUID.randomUUID();
        Long seq=sql.queryForObject("UPDATE conversation SET last_sequence=last_sequence+1 WHERE id=? RETURNING last_sequence",
                Long.class,conversation);
        sql.update("""
                INSERT INTO conversation_message(id,conversation_id,turn_id,sequence,role,client_message_id,text)
                VALUES(?,?,?,?,'user',?,'synthetic follow-up')
                """,message,conversation,turn,seq,UUID.randomUUID());
        sql.update("""
                INSERT INTO conversation_web_input(owner_id,conversation_id,message_id,revision,assistant_generation)
                SELECT ?,conversation_id,id,encode(sha256(convert_to(text,'UTF8')),'hex'),1
                  FROM conversation_message WHERE id=?
                """,owner,message);
        send(client,"POST","/api/test/"+conversation+"/"+message,"[]",200);
        return message;
    }

    @Test void subsequentCommandsCannotInheritAnotherLogin() throws Exception {
        var ref=upload(upload(false));
        confirm(ref);
        var turn=bind(ref).turn().turnId();
        var original=followUp(first,turn);
        var other=followUp(second,turn);
        inputs.checkOrigin(owner,conversation,ref,original);
        assertThrows(ResponseStatusException.class,() -> inputs.checkOrigin(owner,conversation,ref,other));
        send(first,"DELETE",path+"/"+ref,"",200);
    }

    private void revise(UUID message,String text) {
        sql.update("UPDATE conversation_message SET text=? WHERE id=?",text,message);
        sql.update("""
                UPDATE conversation_web_input w SET revision=encode(sha256(convert_to(m.text,'UTF8')),'hex')
                  FROM conversation_message m WHERE m.id=w.message_id AND m.id=?
                """,message);
    }

    @Test void editedPlainMessagesUseEditingLoginAndRollbackRestoresThePreviousAdmission() throws Exception {
        var ref=upload(upload(false));
        confirm(ref);
        var turn=bind(ref).turn().turnId();
        var original=sql.queryForObject("SELECT id FROM conversation_message WHERE turn_id=?",UUID.class,turn);
        var follow=followUp(first,turn);
        String target="/api/test/"+conversation+"/"+follow;
        revise(follow,"revision two");
        assertThrows(ResponseStatusException.class,() -> inputs.checkOrigin(owner,conversation,ref,follow));
        send(second,"POST",target+"?rollback","[]",200);
        revise(follow,"synthetic follow-up");
        inputs.checkOrigin(owner,conversation,ref,follow);
        revise(follow,"revision three");
        send(second,"POST",target,"[]",200);
        assertThrows(ResponseStatusException.class,() -> inputs.checkOrigin(owner,conversation,ref,follow));
        send(first,"POST",target,"[]",200);
        assertThrows(ResponseStatusException.class,() -> inputs.checkOrigin(owner,conversation,ref,follow));
        revise(follow,"revision four");
        send(first,"POST",target,"[]",200);
        inputs.checkOrigin(owner,conversation,ref,follow);
        revise(original,"must not readmit a bound message");
        send(first,"POST","/api/test/"+conversation+"/"+original,"[]",200);
        assertThrows(ResponseStatusException.class,() -> inputs.checkOrigin(owner,conversation,ref,original));
        send(first,"DELETE",path+"/"+ref,"",200);
    }

    private String filing(boolean save,String format,String content) {
        return JSON.writeValueAsString(Map.of("operationId",UUID.randomUUID(),"kind","filing",
                "retention",save ? "saved":"memory","purposes",List.of("display","calculate"),
                "data",Map.of("format",format,"contentBase64",Base64.getEncoder().encodeToString(
                        content.getBytes(java.nio.charset.StandardCharsets.UTF_8)))));
    }

    @Test void reviewedFilingRequiresExactBytesAndCannotPromoteCandidatesOrRevokeTheSource() throws Exception {
        String xml="""
                <html xmlns:ix="http://www.xbrl.org/2013/inlineXBRL" xmlns:xbrli="http://www.xbrl.org/2003/instance"
                  xmlns:iso4217="http://www.xbrl.org/2003/iso4217" xmlns:synthetic="urn:fixture">
                  <xbrli:context id="c">
                    <xbrli:entity><xbrli:identifier scheme="urn:test">probe-secret</xbrli:identifier></xbrli:entity>
                    <xbrli:period><xbrli:instant>2026-01-01</xbrli:instant></xbrli:period>
                  </xbrli:context>
                  <xbrli:unit id="u"><xbrli:measure>iso4217:USD</xbrli:measure></xbrli:unit>
                  <ix:nonFraction contextRef="c" unitRef="u" name="synthetic:Balance">120</ix:nonFraction>
                </html>
                """;
        var allow=Map.of(Access.OWNER_WEB,SourceRights.Decision.ALLOW);
        var policy=new SourceRights.Policy(Set.of("filing","sha256:"+Sha256.hex(xml)),
                Map.of(Access.Purpose.READ,allow,Access.Purpose.CALCULATE,allow,Access.Purpose.DISPLAY,allow),
                "fixture","synthetic",0L,null,0,0,0,-1,0);
        var rights=context.getBean(SourceRights.class);
        var grant=UUID.randomUUID();
        var now=Instant.now();
        rights.db().insert(new RightsMapper.Grant(owner,grant,1,"fixture","LOCAL","US","filing","local","synthetic",
                null,null,now.minusSeconds(1),now.plusSeconds(3600),JSON.writeValueAsString(policy)));
        send(first,"POST",path,filing(false,"ixbrl",xml+" "),422);
        send(first,"POST",path,filing(true,"ixbrl",xml),422);
        var ref=upload(filing(false,"ixbrl",xml));
        confirm(ref);
        var scope=bind(ref);
        assertEquals(grant,inputs.bound(scope).getFirst().rightsRef());
        assertTrue(inputs.facts(scope).isEmpty());
        assertEquals(0,count(ref,"finance_fact","document_id"));
        send(first,"DELETE",path+"/"+ref,"",200);
        assertTrue(rights.db().current(owner,grant).isPresent());
    }

    private static final String TABLE="""
            {"rows":[{"metric":"operatingCash","raw":"11.5","unit":"money","currency":"CNY","scale":"1000",
              "sign":"reported","decimals":1,"period":{"start":"2026-01-01","end":"2026-03-31","basis":"ytd",
              "fiscalYear":2026,"zone":"Asia/Shanghai"},"taxonomy":"local","taxonomyVersion":"1","scope":"consolidated",
              "attribution":"all","comparabilityId":"baseline","dimensions":{},"locator":"probe-secret"}]}
            """;

    @Test void ownerTablesKeepTheirOriginAndDoNotTurnIntoAuditedFacts() throws Exception {
        String table=TABLE;
        for (var save:List.of(false,true)) {
            var ref=upload(filing(save,"json",table));
            confirm(ref);
            assertThrows(ResponseStatusException.class,() -> inputs.facts(owner,conversation,ref,null,"calculate"));
            var scope=bind(ref);
            var material=inputs.bound(scope).getFirst();
            assertTrue(inputs.review(owner,conversation,ref,null,"display").isEmpty());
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

    private String observe(UUID parent) {
        String upload=filing(true,"json",TABLE).replace("\"display\"","\"display\",\"observe\"");
        return parent==null ? upload : upload.replace("\"format\":","\"seriesRef\":\""+parent+"\",\"format\":");
    }

    private List<PrivateInput.Series> sources() throws Exception {
        var request=HttpRequest.newBuilder(URI.create(host+path)).GET().build();
        var response=first.send(request,HttpResponse.BodyHandlers.ofString());
        assertEquals(200,response.statusCode());
        assertEquals("no-store",response.headers().firstValue("Cache-Control").orElseThrow());
        assertFalse(response.body().contains("probe-secret"));
        assertFalse(response.body().contains("operatingCash"));
        assertFalse(response.body().contains("\"11.5\""));
        return Arrays.asList(JSON.readValue(response.body(),PrivateInput.Series[].class));
    }

    @Test void observeIsSeparateFromSavingAndLimitedToPersonalTables() throws Exception {
        send(first,"POST",path,observe(null).replace("\"saved\"","\"memory\""),422);
        send(first,"POST",path,observe(null).replace("\"observe\"","\"3\""),422);
        send(first,"POST",path,observe(null).replace("\"observe\"","\" observe\""),422);
        send(first,"POST",path,observe(null).replace("\"json\"","\"pdf\""),422);
        send(first,"POST",path,observe(null).replace("\"json\"","\"ixbrl\""),422);
        send(first,"POST",path,upload(true).replace("\"display\"","\"display\",\"observe\""),422);
        send(first,"POST",path,observe(UUID.randomUUID()).replace(",\"observe\"",""),422);
        var unapproved=upload(filing(true,"json",TABLE));
        confirm(unapproved);
        assertTrue(sources().isEmpty());
        send(first,"POST",path,observe(unapproved),404);
        var request=observe(null);
        var pending=upload(request);
        assertTrue(send(first,"GET",path+"/"+pending,"",200).contains("观察任务需另行确认"));
        assertTrue(sources().isEmpty());
        send(first,"POST",path,request.replace(",\"observe\"",""),409);
        confirm(pending);
        var row=sources().getFirst();
        assertEquals(pending,row.privateInputRef());
        assertEquals(pending,row.groupRef());
        assertTrue(row.expiresAt().isAfter(row.confirmedAt()));
        send(first,"DELETE",path+"/"+pending,"",200);
        send(first,"DELETE",path+"/"+unapproved,"",200);
    }

    @Test void observationCannotCrossAccountsConversationsOrRevocationDuringConfirmation() throws Exception {
        var ref=upload(observe(null));
        confirm(ref);
        var other=JSON.readTree(send(stranger,"GET","/api/session","",200)).get("owner").asString();
        for (var candidate:List.of(owner,other)) {
            UUID chat=UUID.randomUUID();
            sql.update("INSERT INTO conversation(id,owner_id,entry,title) VALUES(?,?,'CHAT','fixture')",chat,candidate);
            String otherPath=path.replace(conversation.toString(),chat.toString());
            var client=candidate.equals(owner) ? first : stranger;
            assertEquals("[]",send(client,"GET",otherPath,"",200));
            send(client,"POST",otherPath,observe(ref),404);
        }
        send(stranger,"GET",path,"",404);
        send(stranger,"DELETE",path+"/"+ref,"",404);
        var next=upload(observe(ref));
        send(first,"DELETE",path+"/"+ref,"",200);
        send(first,"POST",path+"/"+next+"/confirm",JSON.writeValueAsString(new PrivateInput.Confirm(UUID.randomUUID(),1)),404);
        assertEquals(0,count(next,"finance_private_input","id"));
        assertTrue(sources().isEmpty());
        send(first,"DELETE",path+"/"+next,"",200);
    }

    // Run W's exact mapped queries. The work package keeps its mapper and candidate classes package-private.
    private static final String OBSERVATIONS="com.linkmind.conversation.work.ObservationEvidenceMapper.";

    private List<String> catalog(String account, String model) {
        var args=new HashMap<String,Object>();
        args.put("owner",account);
        args.put("origin",conversation);
        args.put("model",model);
        args.put("asOf",Instant.now());
        try (var session=context.getBean(SqlSessionFactory.class).openSession()) {
            return session.selectList(OBSERVATIONS+"catalog",args).stream()
                    .map(row -> JSON.valueToTree(row).path("ref").asString()).toList();
        }
    }

    private List<Fact> changes(String series) {
        try (var session=context.getBean(SqlSessionFactory.class).openSession()) {
            return session.<String>selectList(OBSERVATIONS+"changes",Map.of("owner",owner,"origin",conversation,
                    "series",series,"after",Instant.EPOCH,"asOf",Instant.now(),"view","system",
                    "purpose",Access.Purpose.OBSERVE.name(),"destination",Access.OWNER_WEB,"offset",0)).stream()
                    .map(row -> JSON.readValue(row,Fact.class)).toList();
        }
    }

    @Test void backgroundCatalogSeesOnlyExplicitlyLinkedLocalVersionsAndNoModelGrants() throws Exception {
        var ordinary=upload(filing(true,"json",TABLE));
        confirm(ordinary);
        var portfolio=upload(upload(true));
        confirm(portfolio);
        assertTrue(catalog(owner,null).isEmpty());
        var a=upload(observe(null));
        confirm(a);
        var key=catalog(owner,null).getFirst();
        assertEquals(1,changes(key).size());
        var b=upload(observe(a));
        confirm(b);
        assertEquals(List.of(key,key),catalog(owner,null));
        var rows=changes(key);
        assertEquals(2,rows.size());
        assertTrue(rows.stream().allMatch(f -> a.equals(f.subject().issuerId()) && f.subject().listingId()==null
                && f.subject().securityId()==null && !f.quality().verified()));
        assertNotEquals(rows.getFirst().rightsRef(),rows.getLast().rightsRef());
        assertTrue(catalog(owner,"fixture/model").isEmpty());
        var other=JSON.readTree(send(stranger,"GET","/api/session","",200)).get("owner").asString();
        assertTrue(catalog(other,null).isEmpty());
        var c=upload(observe(null));
        confirm(c);
        assertEquals(2,catalog(owner,null).stream().distinct().count());
        assertEquals(2,sources().stream().filter(s -> a.equals(s.groupRef())).count());
        send(first,"DELETE",path+"/"+a,"",200);
        assertEquals(b,changes(key).getFirst().ref().documentId());
        send(first,"POST",path,observe(a),404);
        send(first,"DELETE",path+"/"+b,"",200);
        assertTrue(changes(key).isEmpty());
        for (var id:List.of(ordinary,portfolio,c)) send(first,"DELETE",path+"/"+id,"",200);
        assertTrue(catalog(owner,null).isEmpty());
    }
}
