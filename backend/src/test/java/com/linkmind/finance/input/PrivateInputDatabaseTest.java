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
                context.getBean(SourceRights.class),context.getBean(ConversationSchema.class),context.getBean(PlatformTransactionManager.class));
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
                context.getBean(SourceRights.class),context.getBean(ConversationSchema.class),context.getBean(PlatformTransactionManager.class));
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
        var id=upload(upload(false));
        send(first,"DELETE",path+"/"+id,"",200);
        send(first,"GET",path+"/"+id,"",404);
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
}
