package com.linkmind.finance.result;

import com.linkmind.finance.data.evidence.*;
import com.linkmind.finance.data.instrument.Subject;
import com.linkmind.finance.data.source.*;
import com.linkmind.finance.data.source.Access.Purpose;
import com.linkmind.finance.data.source.SourceRights.Decision;
import com.linkmind.finance.portfolio.Portfolio;
import com.linkmind.finance.portfolio.Portfolio.*;
import com.linkmind.finance.portfolio.PortfolioScenario;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static com.linkmind.finance.data.source.Access.OWNER_WEB;
import static java.math.BigDecimal.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_DATABASE_TESTS",matches="1")
@EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_TEST_SCHEMA",matches="memory_test_[a-f0-9]{32}")
@EnabledIfEnvironmentVariable(named="LINKMIND_DB_PORT",matches="[0-9]{4,5}")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PortfolioQuotesDatabaseTest {
    private final ObjectMapper json=new ObjectMapper();
    private final Instant start=Instant.now().minusSeconds(90).truncatedTo(ChronoUnit.SECONDS);
    private final Instant expiry=start.plusSeconds(3600);
    private final UUID cn=UUID.randomUUID(),hk=UUID.randomUUID();
    private AnnotationConfigApplicationContext context;
    private SourceRights rights;
    private EvidenceStore store;
    private PortfolioQuotes quotes;
    private PortfolioScenario scenario;
    private String owner;
    private JdbcTemplate db;

    @BeforeAll void connect() {
        var env=System.getenv();
        var schema=env.get("LINKMIND_MEMORY_TEST_SCHEMA");
        var data=new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:"+env.get("LINKMIND_DB_PORT")
                +"/linkmind_demo?currentSchema="+schema,env.getOrDefault("LINKMIND_DB_USER",System.getProperty("user.name")),
                env.getOrDefault("LINKMIND_DB_PASSWORD",""));
        Flyway.configure().dataSource(data).schemas(schema).load().migrate();
        context=new AnnotationConfigApplicationContext();
        context.registerBean(DataSource.class,()->data);
        context.scan("com.linkmind.persistence");
        context.refresh();
        rights=new SourceRights(context.getBean(RightsMapper.class),json);
        store=new EvidenceStore(context.getBean(EvidenceMapper.class),rights,json,
                new TransactionTemplate(new DataSourceTransactionManager(data)));
        quotes=new PortfolioQuotes(store,context.getBean(PortfolioQuotes.Observations.class));
        db=new JdbcTemplate(data);
    }

    @AfterAll void close() { if (context!=null) context.close(); }

    @BeforeEach void setup() {
        owner=UUID.randomUUID().toString();
        var tick=new Tick("private",start,start,"UTC","regular",Delay.snapshot);
        var portfolio=new Portfolio(UUID.randomUUID(),start,"CNY",List.of(
                new Position(UUID.randomUUID(),Kind.security,cn,"XSHG",TEN,null,"CNY",start,null),
                new Position(UUID.randomUUID(),Kind.security,hk,"XHKG",TEN,null,"HKD",start,null)));
        var market=new Market(start,List.of(new Quote(cn,"CNY",valueOf(100),ONE,start,tick),
                new Quote(hk,"HKD",valueOf(100),ONE,start,tick)),List.of(new Fx("HKD","CNY",new BigDecimal("0.9"),tick)),List.of());
        scenario=new PortfolioScenario(portfolio,market,List.of());
    }

    private Fact observe(UUID listing,String value,int seconds,String delay,int mandatedDelay) {
        return observe(listing,value,seconds,delay,mandatedDelay,start.plusSeconds(600));
    }

    private Fact observe(UUID listing,String value,int seconds,String delay,int mandatedDelay,Instant realtimeUntil) {
        boolean fx=listing==null;
        var permissions=new EnumMap<Purpose,Map<String,Decision>>(Purpose.class);
        for (var purpose:List.of(Purpose.READ,Purpose.DISPLAY,Purpose.CALCULATE,Purpose.REPLAY,
                Purpose.RETAIN,Purpose.RETAIN_RAW,Purpose.RETAIN_IDENTIFIER,Purpose.RETAIN_DERIVED))
            permissions.put(purpose,Map.of(OWNER_WEB,Decision.ALLOW));
        String market=fx ? "FX" : listing.equals(cn) ? "CN" : "HK";
        String metric=fx ? "rate" : "price";
        var policy=new SourceRights.Policy(Set.of(metric),permissions,"synthetic","synthetic",0L,
                "fixture",5,2,100,mandatedDelay,86400);
        var grant=UUID.randomUUID();
        rights.db().insert(new RightsMapper.Grant(owner,grant,1,"fixture","REST",market,
                fx ? "fx" : "quote","local","test",null,null,start.minusSeconds(3600),expiry,json.writeValueAsString(policy)));
        var at=start.plusSeconds(seconds);
        var day=at.atZone(ZoneOffset.UTC).toLocalDate();
        var dims=new HashMap<String,String>();
        dims.put("delayStatus",delay);
        if (realtimeUntil!=null) dims.put("realtimeUntil",realtimeUntil.toString());
        if (fx) {
            dims.put("from","HKD");
            dims.put("to","CNY");
        } else {
            dims.put("adjustment","none");
            dims.put("multiplier","1");
            dims.put("corporateActionBasis",start.toString());
        }
        var id=UUID.randomUUID();
        var fact=new Fact(new FactRef(id,1,"row/0","1"),new Subject(id,fx?null:id,listing,null,day),
                market,metric,"market","1","spot","instrument",null,dims,
                new Fact.Period(null,day,"instant",null,null,day,"regular","UTC",at,null),
                value,value,null,fx?"ratio":"price",hk.equals(listing)?"HKD":"CNY","1","positive",2,List.of(),
                new InformationTime(at,null,"UTC",at,at,at,false,null),
                new Fact.Provenance("fixture",id.toString(),"1","row/0",null,null,"1",null),
                Quality.available(),grant,1,expiry,0L,List.of(),List.of());
        assertTrue(store.record(owner,List.of(fact)));
        return fact;
    }

    @Test void freshBatchIsFrozenWithNoPrivateIdentifierAndReplaysExactVersion() {
        observe(cn,"100",30,"realtime",0);
        observe(hk,"101",20,"realtime",0);
        var newer=observe(hk,"102",30,"realtime",0);
        observe(null,"0.91",30,"realtime",0);
        var op=UUID.randomUUID();
        var result=quotes.refresh(owner,op,scenario).orElseThrow();
        var frozen=result.snapshot();
        assertNull(frozen.portfolioVersion());
        assertFalse(json.writeValueAsString(frozen).contains(scenario.portfolio().portfolioVersion().toString()));
        assertEquals(3,frozen.members().size());
        assertTrue(frozen.members().contains(newer.ref()));
        assertEquals(0,new BigDecimal("1928.20").compareTo(
                new PortfolioScenario(scenario.portfolio(),result.market(),List.of()).value().net()));
        assertEquals(0,db.queryForObject("SELECT count(*) FROM finance_source_dispatch WHERE owner_id=?",Integer.class,owner));
        assertEquals(1,db.queryForObject("SELECT count(*) FROM finance_snapshot WHERE owner_id=?",Integer.class,owner));
        observe(hk,"103",60,"realtime",0);
        var restarted=new PortfolioQuotes(store,context.getBean(PortfolioQuotes.Observations.class));
        assertEquals(result,restarted.refresh(owner,op,scenario).orElseThrow());
        assertEquals(result.market(),restarted.replay(owner,frozen,Purpose.DISPLAY).orElseThrow());
        assertTrue(restarted.replay("other",frozen,Purpose.DISPLAY).isEmpty());
        assertTrue(restarted.replay(owner,frozen,Purpose.EXPORT).isEmpty());
        assertTrue(restarted.replay(owner,frozen,Purpose.MODEL).isEmpty());
        assertTrue(rights.revoke(owner,newer.rightsRef(),1));
        assertTrue(restarted.replay(owner,frozen,Purpose.DISPLAY).isEmpty());
        assertTrue(store.db().load(owner,frozen.id()).isEmpty());
    }

    @Test void partialCoverageOldConflictingOrDelayedTicksNeverReplaceBaseline() {
        assertTrue(quotes.refresh(owner,UUID.randomUUID(),scenario).isEmpty());
        observe(cn,"100",30,"realtime",0);
        observe(hk,"102",30,"realtime",0);
        assertTrue(quotes.refresh(owner,UUID.randomUUID(),scenario).isEmpty());
        observe(null,"0.91",30,"realtime",60);
        assertTrue(quotes.refresh(owner,UUID.randomUUID(),scenario).isEmpty());
        observe(null,"0.91",30,"unknown",0);
        assertTrue(quotes.refresh(owner,UUID.randomUUID(),scenario).isEmpty());
        observe(null,"0.91",40,"realtime",0);
        observe(hk,"109",30,"realtime",0);
        assertTrue(quotes.refresh(owner,UUID.randomUUID(),scenario).isEmpty());
        assertEquals(0,db.queryForObject("SELECT count(*) FROM finance_snapshot WHERE owner_id=?",Integer.class,owner));
        assertEquals(0,new BigDecimal("1900").compareTo(scenario.value().net()));
    }

    @Test void activeRetentionAloneCannotEstablishCurrentPrices() {
        observe(cn,"100",30,"realtime",0);
        observe(hk,"102",30,"realtime",0);
        observe(null,"0.91",30,"realtime",0,null);
        assertTrue(quotes.refresh(owner,UUID.randomUUID(),scenario).isEmpty());
        observe(null,"0.92",40,"realtime",0,start.plusSeconds(41));
        assertTrue(quotes.refresh(owner,UUID.randomUUID(),scenario).isEmpty());
        assertEquals(0,db.queryForObject("SELECT count(*) FROM finance_snapshot WHERE owner_id=?",Integer.class,owner));
    }

    @Test void individualFactWithdrawalInvalidatesReplayEvenWhenTheSourceGrantRemainsActive() {
        observe(cn,"100",30,"realtime",0);
        observe(hk,"102",30,"realtime",0);
        var fx=observe(null,"0.91",30,"realtime",0);
        var frozen=quotes.refresh(owner,UUID.randomUUID(),scenario).orElseThrow().snapshot();
        var t=Instant.now().truncatedTo(ChronoUnit.MICROS);
        var withdrawn=new InformationTime(t,null,"UTC",t,t,t,false,null);
        assertTrue(store.event(owner,fx.ref(),false,UUID.randomUUID(),EvidenceStore.Event.WITHDRAW,null,withdrawn));
        assertTrue(rights.allows(owner,List.of(fx.rightsRef()),Purpose.DISPLAY,OWNER_WEB));
        assertTrue(quotes.replay(owner,frozen,Purpose.DISPLAY).isEmpty());
    }

    @Test void privateActionHistoryIsRequiredForValidationButNeverCopiedIntoSharedFacts() {
        var before=start.minusSeconds(120);
        var lot=new Position(UUID.randomUUID(),Kind.security,cn,"XSHG",TEN,null,"CNY",before,null);
        var p=new Portfolio(UUID.randomUUID(),before,"CNY",List.of(lot));
        var tick=new Tick("private",start,start,"UTC","regular",Delay.snapshot);
        var action=new Action(cn,start,TWO,ONE,"CNY",tick);
        var base=new Market(start,List.of(new Quote(cn,"CNY",valueOf(50),ONE,start,tick)),List.of(),List.of(action));
        var adjusted=new PortfolioScenario(p,base,List.of());
        observe(cn,"51",30,"realtime",0);
        var result=quotes.refresh(owner,UUID.randomUUID(),adjusted).orElseThrow();
        assertTrue(result.market().actions().isEmpty());
        assertEquals(1,result.snapshot().members().size());
        var replay=quotes.replay(owner,result.snapshot(),Purpose.DISPLAY).orElseThrow();
        assertTrue(replay.actions().isEmpty());
        var joined=new Market(replay.asOf(),replay.quotes(),replay.fx(),base.actions());
        assertEquals(0,valueOf(1030).compareTo(new PortfolioScenario(p,joined,List.of()).value().net()));
    }

    @Test void unchangedObservationTimesCannotBeRelabeledByTheCurrentCheck() {
        observe(cn,"100",0,"realtime",0);
        observe(hk,"100",0,"realtime",0);
        observe(null,"0.90",0,"realtime",0);
        assertTrue(quotes.refresh(owner,UUID.randomUUID(),scenario).isEmpty());
    }
}
