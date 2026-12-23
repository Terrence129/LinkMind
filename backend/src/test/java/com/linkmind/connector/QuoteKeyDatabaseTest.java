package com.linkmind.connector;

import com.linkmind.connector.catalog.AppCatalog;
import com.linkmind.connector.finance.*;
import com.linkmind.connector.oauth.ConnectorVault;
import com.linkmind.connector.protocol.*;
import com.linkmind.finance.data.instrument.Instruments;
import com.linkmind.finance.data.source.*;
import com.linkmind.finance.input.PrivateInputFixture;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.*;
import org.springframework.core.env.MapPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import tools.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** The real vault, workspace login and connection version trigger, without a network client session. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_DATABASE_TESTS",matches="1")
@EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_TEST_SCHEMA",matches="memory_test_[a-f0-9]{32}")
class QuoteKeyDatabaseTest extends PrivateInputFixture {
    @Profile("private-input-fixture")
    static class Setup {
        @Bean Connections connections(ConnectorMapper db,ObjectMapper json,TransactionTemplate tx,ConnectorHttp http) {
            var vault=new ConnectorVault(Base64.getEncoder().encodeToString(new byte[32]),"unused");
            return new Connections(db,new ConnectorTransport(http),http,vault,null,new AppCatalog(http,json,""),json,tx);
        }
    }

    @Override protected void configure(AnnotationConfigWebApplicationContext context) {
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("quote-fixture",
                Map.of("linkmind.finance.offers","[]","linkmind.connectors.replay-origin","")));
        context.register(Setup.class,ConnectorHttp.class,Instruments.class,FinancialSources.class);
    }

    @Test void signedQuoteSecretsAreEncryptedNotSharedAndRotationInvalidatesRights() throws Exception {
        var json=context.getBean(ObjectMapper.class);
        var db=context.getBean(ConnectorMapper.class);
        var connections=context.getBean(Connections.class);
        var route="/api/connectors/financial-sources";
        var key=new Longbridge.QuoteKey("synthetic_key","probe-secret","synthetic_token");
        String body=json.writeValueAsString(Map.of("account","anonymous","credentials",key));
        String reply=send(first,"POST",route+"/quote-key",body,200);
        var id=UUID.fromString(json.readTree(reply).get("id").asString());
        var row=db.account(owner,id).orElseThrow();
        assertEquals("READY",row.status());
        assertEquals(List.of("quote"),connections.view(row).allowed());
        assertEquals(key,connections.quoteKey(row));
        assertThrows(IllegalArgumentException.class,()->connections.credential(row));
        assertFalse(db.keyCipher(owner,row.credentialId(),Longbridge.SERVICE).orElseThrow().contains(key.secret()));
        assertTrue(connections.forAgent(owner,true).isEmpty());
        assertEquals("[]",send(first,"GET",route,"",200));
        send(first,"POST",route+"/approve","{\"version\":\"not-reviewed\"}",409);
        var rights=context.getBean(SourceRights.class);
        var ref=UUID.randomUUID();
        rights.db().insert(new RightsMapper.Grant(owner,ref,1,"longbridge","REST","US","quote","test","test",
                id,row.version(),Instant.now(),Instant.now().plusSeconds(60),"{}"));
        assertTrue(rights.db().current(owner,ref).isPresent());
        var next=new Longbridge.QuoteKey("next","new_secret","synthetic_next");
        var changed=connections.change(owner,id,"authorize",new Connections.Change(row.version(),null,null,null,
                json.writeValueAsString(next),true));
        assertTrue(rights.db().current(owner,ref).isEmpty());
        var rotated=db.account(owner,id).orElseThrow();
        assertEquals(next,connections.quoteKey(rotated));
        assertTrue(rotated.version()>row.version());
        assertThrows(IllegalArgumentException.class,()->connections.change(owner,id,"pause",
                new Connections.Change(row.version(),null,null,null,null,null)));
        connections.change(owner,id,"disconnect",new Connections.Change(changed.connection().version(),null,null,null,null,null));
        assertTrue(db.keyCipher(owner,row.credentialId(),Longbridge.SERVICE).isEmpty());
    }
}
