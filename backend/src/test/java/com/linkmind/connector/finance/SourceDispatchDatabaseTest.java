package com.linkmind.connector.finance;

import com.linkmind.connector.protocol.ConnectorHttp.Response;
import com.linkmind.finance.data.source.*;
import com.linkmind.finance.data.source.Access.*;
import com.linkmind.finance.data.source.SourceRights.Decision;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import javax.sql.DataSource;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static com.linkmind.finance.data.source.Access.OWNER_WEB;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_DATABASE_TESTS", matches="1")
@EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_TEST_SCHEMA", matches="memory_test_[a-f0-9]{32}")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SourceDispatchDatabaseTest {
    private AnnotationConfigApplicationContext context;
    private SourceRights rights;
    private TransactionTemplate tx;
    private DispatchMapper db;
    private final String owner=UUID.randomUUID().toString();
    private final Instant expiry=Instant.now().plusSeconds(3600).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);

    @BeforeAll void setup() {
        var env=System.getenv();
        var schema=env.get("LINKMIND_MEMORY_TEST_SCHEMA");
        var port=Objects.requireNonNull(env.get("LINKMIND_DB_PORT"));
        var data=new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:"+port+"/linkmind_demo?currentSchema="+schema,
                env.get("LINKMIND_DB_USER"),env.get("LINKMIND_DB_PASSWORD"));
        Flyway.configure().dataSource(data).schemas(schema).load().migrate();
        context=new AnnotationConfigApplicationContext();
        context.registerBean(DataSource.class,()->data);
        context.scan("com.linkmind.persistence");
        context.refresh();
        tx=new TransactionTemplate(new DataSourceTransactionManager(data));
        db=context.getBean(DispatchMapper.class);
        rights=new SourceRights(context.getBean(RightsMapper.class),SourceReader.JSON);
    }
    @AfterAll void close() { if (context!=null) context.close(); }

    private SourceRights.Policy policy(String domain,int daily,Long cost) {
        var allow=Map.of(OWNER_WEB,Decision.ALLOW);
        return new SourceRights.Policy(Set.of("price"),Map.of(Purpose.READ,allow,Purpose.DISPLAY,allow),
                "test","synthetic",cost,domain,10,2,daily,0,90);
    }
    private Access grant(SourceRights.Policy p,Protocol protocol) {
        UUID id=UUID.randomUUID();
        rights.db().insert(new RightsMapper.Grant(owner,id,1,"synthetic",protocol.name(),"CN","quote","test","test",
                null,null,Instant.now(),expiry,rights.json().writeValueAsString(p)));
        return new Access(owner,id,1,"synthetic",protocol,Purpose.DISPLAY,OWNER_WEB,"CN","quote","test",
                UUID.randomUUID(),expiry,new Budget(expiry,8,2048,2,0,0));
    }
    private SourceDispatch gate(Access access,SourceRights.Policy policy) {
        return new SourceDispatch(access,rights,Set.of("price"),policy,db,tx,()->true);
    }
    private void denied(String reason,Runnable action) {
        assertEquals(reason,assertThrows(SourceDispatch.Rejected.class,action::run).getMessage());
    }

    @Test void sharedDailyAndCooldownAcrossProtocolsAreNotBypassed() {
        var calls=new AtomicInteger();
        for (int daily : List.of(1,10)) {
            var p=policy(UUID.randomUUID().toString(),daily,0L);
            var a=grant(p,Protocol.MCP);
            var b=grant(p,Protocol.REST);
            var first=gate(a,p);
            denied("rate_limited",()->first.exchange(()->{
                calls.incrementAndGet();
                return new Response(429,Map.of("retry-after","30"),"{}");
            }));
            assertEquals(1,first.requests());
            denied(daily==1?"daily_limited":"cooldown",()->gate(b,p).exchange(()->fail("over quota")));
            assertEquals(1,db.usage("synthetic:"+p.quotaDomain(),Instant.EPOCH).daily());
        }
        assertEquals(2,calls.get());
    }

    @Test void noReissueOnRecoveryAndNoDeliveryAfterRevoke() {
        var p=policy(UUID.randomUUID().toString(),10,0L);
        var a=grant(p,Protocol.REST);
        var good=new Response(200,Map.of(),"{}");
        assertSame(good,gate(a,p).exchange(()->good));
        denied("already_dispatched_or_revoked",()->gate(a,p).exchange(()->fail("duplicate")));
        var b=grant(p,Protocol.REST);
        denied("access_changed",()->gate(b,p).exchange(()->{
            assertTrue(rights.revoke(owner,b.rightsRef(),1));
            return good;
        }));
        denied("access_changed",()->gate(b,p).exchange(()->fail("revoked")));
        assertFalse(rights.allows(owner,List.of(a.rightsRef(),b.rightsRef()),Purpose.DISPLAY,OWNER_WEB));
        assertFalse(rights.allows(owner,List.of(a.rightsRef()),Purpose.MODEL,"test"));
    }

    @Test void changeBetweenReservationAndWireDoesNotCountAsExchange() {
        var p=policy(UUID.randomUUID().toString(),1,0L);
        var a=grant(p,Protocol.REST);
        var checks=new AtomicInteger();
        var dispatch=new SourceDispatch(a,rights,Set.of("price"),p,db,tx,()->checks.incrementAndGet()==1);
        denied("access_changed",()->dispatch.exchange(()->fail("late send")));
        assertEquals(0,dispatch.requests());
        assertEquals(0,db.usage("synthetic:"+p.quotaDomain(),Instant.EPOCH).daily());
        denied("already_dispatched_or_revoked",()->gate(a,p).exchange(()->fail("recovery")));
    }

    @Test void identifierRevocationBetweenCatalogAndDocumentStopsTheNextExchange() {
        var p=policy(UUID.randomUUID().toString(),10,0L);
        var dispatch=gate(grant(p,Protocol.REST),p);
        var identity=new SourceRights.Policy(Set.of("identity"),
                Map.of(Purpose.SEND_IDENTIFIER,Map.of("synthetic",Decision.ALLOW)),
                "test","synthetic",0L,null,0,0,0,-1,0);
        var allowed=grant(identity,Protocol.LOCAL);
        dispatch.identifiers(Set.of(allowed.rightsRef()));
        dispatch.exchange(()->new Response(200,Map.of(),"{}"));
        assertTrue(rights.revoke(owner,allowed.rightsRef(),1));
        denied("identifier_denied",()->dispatch.exchange(()->fail("identifier disclosed")));
        assertEquals(1,dispatch.requests());
    }

    @Test void zeroBudgetBlocksPaidUnknownAndTransactions() {
        var p=policy(UUID.randomUUID().toString(),10,1L);
        var a=grant(p,Protocol.REST);
        denied("budget",()->gate(a,p).exchange(()->fail("paid")));
        var unknown=policy(p.quotaDomain(),10,null);
        denied("cost_unknown",()->gate(grant(unknown,Protocol.REST),unknown));
        tx.executeWithoutResult(status->denied("transaction_open",()->gate(a,p).check()));
        assertEquals(0,db.usage("synthetic:"+p.quotaDomain(),Instant.EPOCH).daily());
    }

    @Test void changedOffersRequireNewConsentAndOldVersionsCannotReopen() {
        var p=policy(UUID.randomUUID().toString(),10,0L);
        var offer=new FinancialSources.Offer(owner,"licensed",Protocol.LOCAL,"CN","filing","local",
                null,null,expiry,p,List.of(),List.of());
        String data=rights.json().writeValueAsString(List.of(offer));
        var versions=FinancialSources.reviewed(data);
        String version=versions.keySet().iterator().next();
        var id=UUID.randomUUID();
        tx.executeWithoutResult(status->{
            rights.db().lock(owner);
            rights.db().insert(offer.grant(id,version,rights.json()));
        });
        assertEquals(1,rights.db().activeOffers(owner).size());
        var changed=FinancialSources.reviewed(data.replace("synthetic","changed"));
        rights.db().retire(rights.json().writeValueAsString(changed.keySet()));
        rights.db().retire(rights.json().writeValueAsString(versions.keySet()));
        assertTrue(rights.db().current(owner,id).isEmpty());
        assertThrows(RuntimeException.class,()->FinancialSources.reviewed(data.replace("licensed","hkexnews")));
        assertThrows(RuntimeException.class,()->FinancialSources.reviewed(data.replace("LOCAL","REST")));
    }
}
