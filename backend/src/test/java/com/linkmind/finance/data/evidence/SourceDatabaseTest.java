package com.linkmind.finance.data.evidence;

import com.linkmind.connector.ConnectorMapper;
import com.linkmind.finance.data.instrument.*;
import com.linkmind.finance.data.source.*;
import com.linkmind.finance.data.source.Access.Purpose;
import com.linkmind.finance.data.source.SourceRights.Decision;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import static com.linkmind.finance.data.source.Access.OWNER_WEB;
import static com.linkmind.finance.data.source.KnowledgeView.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_DATABASE_TESTS", matches="1")
@EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_TEST_SCHEMA", matches="memory_test_[a-f0-9]{32}")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SourceDatabaseTest {
    private final ObjectMapper json=new ObjectMapper();
    private final Instant t=Instant.parse("2024-01-01T00:00:00Z");
    private final Instant expires=Instant.now().plusSeconds(3600).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
    private AnnotationConfigApplicationContext context;
    private JdbcTemplate jdbc;
    private EvidenceStore store;
    private SourceRights rights;
    private Instruments instruments;
    private String owner;
    private UUID grant;
    private ObjectNode sample;

    @BeforeAll void connect() {
        var env = System.getenv();
        var schema=env.get("LINKMIND_MEMORY_TEST_SCHEMA");
        var port=Objects.requireNonNull(env.get("LINKMIND_DB_PORT"));
        var data=new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:"+port+"/linkmind_demo?currentSchema="+schema,
                env.getOrDefault("LINKMIND_DB_USER",System.getProperty("user.name")),env.getOrDefault("LINKMIND_DB_PASSWORD",""));
        Flyway.configure().dataSource(data).schemas(schema).load().migrate();
        context=new AnnotationConfigApplicationContext();
        context.registerBean(DataSource.class,()->data);
        context.scan("com.linkmind.persistence");
        context.refresh();
        jdbc=new JdbcTemplate(data);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(data));
        rights=new SourceRights(context.getBean(RightsMapper.class),json);
        store=new EvidenceStore(context.getBean(EvidenceMapper.class),rights,json,tx);
        instruments=new Instruments(context.getBean(InstrumentMapper.class),rights,json,tx);
    }
    @AfterAll void close() { if (context!=null) context.close(); }

    @BeforeEach void setup() {
        owner=UUID.randomUUID().toString();
        grant=issue(null,"filing",Set.of("operatingCash","revenue","identity"));
        sample=(ObjectNode)json.readTree(getClass().getResourceAsStream("/finance/data/valid.json")).get("fact");
    }

    private UUID issue(UUID connection,String dataset,Set<String> fields) {
        var purposes=new EnumMap<Purpose,Map<String,Decision>>(Purpose.class);
        for (var p : List.of(Purpose.READ,Purpose.DISPLAY,Purpose.RETAIN,Purpose.RETAIN_IDENTIFIER,Purpose.RETAIN_RAW,
                Purpose.RETAIN_DERIVED,Purpose.REPLAY,Purpose.OBSERVE,Purpose.CALCULATE))
            purposes.put(p,Map.of(OWNER_WEB,Decision.ALLOW));
        purposes.put(Purpose.MODEL,Map.of("fixture/snapshot",Decision.ALLOW));
        var policy=new SourceRights.Policy(fields,purposes,"test","synthetic",0L,"fixture",5,2,10,0,1_000_000_000L);
        UUID id=UUID.randomUUID();
        rights.db().insert(new RightsMapper.Grant(owner,id,1,"synthetic","REST","CN",dataset,"local","test",
                connection,connection==null?null:1L,t,expires,json.writeValueAsString(policy)));
        return id;
    }

    private InformationTime times(int publish,int provider,int validate) {
        return new InformationTime(t.plusSeconds(publish),null,"UTC",t.plusSeconds(provider),
                t.plusSeconds(validate),t.plusSeconds(validate),false,null);
    }

    private Fact fact(int rev,String metric,String value,InformationTime time) {
        var node=sample.deepCopy();
        node.put("rightsRef",grant.toString()).put("expiresAt",expires.toString()).put("metric",metric)
                .put("value",value).put("raw",new BigDecimal(value).movePointLeft(4).toPlainString());
        ((ObjectNode)node.get("ref")).put("rev",rev).put("factKey","p1/"+metric);
        ((ObjectNode)node.get("evidence")).put("sourceVersion","H1-"+rev).put("locator","p1/"+metric);
        node.set("time",json.valueToTree(time));
        return json.treeToValue(node,Fact.class);
    }

    @Test void reconstructsEachClockAtBoundariesAndRetainsUncorrectedFields() {
        var a=fact(1,"operatingCash","120",times(10,12,15));
        var unrelated=fact(1,"revenue","0",a.time());
        var b=fact(2,"operatingCash","100",times(30,35,40));
        assertTrue(store.record(owner,List.of(a,unrelated)));
        assertFalse(store.record(owner,List.of(a,unrelated)));
        assertTrue(store.record(owner,List.of(b)));
        var order=List.of(b.ref(),unrelated.ref(),a.ref());
        assertEquals(order,store.resolveAll(owner,order,t.plusSeconds(45),SYSTEM,Purpose.READ,OWNER_WEB).stream()
                .map(Fact::ref).toList());
        store.event(owner,a.ref(),false,UUID.randomUUID(),EvidenceStore.Event.SUPERSEDE,b.ref(),b.time());
        var expected=Map.of(PUBLIC,"-,120,120,120,100,100,100",SYSTEM,"-,-,120,120,120,120,100",
                PROVIDER,"-,-,120,120,120,100,100");
        expected.forEach((view,values)->{
            var actual=new ArrayList<String>();
            for (int second : new int[]{9,10,15,29,30,39,40}) {
                var rows=store.history(owner,a.subject(),a.metric(),a.period().start(),a.period().end(),
                        t.plusSeconds(second),view,Purpose.REPLAY,OWNER_WEB);
                actual.add(rows.isEmpty()?"-":rows.getFirst().value());
            }
            assertEquals(values,String.join(",",actual));
        });
        assertEquals("0",store.resolve(owner,unrelated.ref(),Instant.now(),SYSTEM,Purpose.DISPLAY,OWNER_WEB).orElseThrow().value());
        assertEquals(3,store.db().changes(owner,a.subject().issuerId(),0,10).size());
    }

    @Test void observedAndEffectiveDatesAlsoConstrainExactReadsAndSnapshotBatches() {
        var node=(ObjectNode)json.valueToTree(fact(1,"revenue","10",times(1,2,3)));
        ((ObjectNode)node.get("period")).put("observedAt",t.plusSeconds(10).toString())
                .put("effectiveAt",t.plusSeconds(20).toString());
        var fact=json.treeToValue(node,Fact.class);
        store.record(owner,List.of(fact));
        for (var view:KnowledgeView.values()) {
            assertTrue(store.resolve(owner,fact.ref(),t.plusSeconds(15),view,Purpose.READ,OWNER_WEB).isEmpty());
            assertTrue(store.resolveAll(owner,List.of(fact.ref()),t.plusSeconds(19),view,Purpose.READ,OWNER_WEB).isEmpty());
            assertEquals(1,store.resolveAll(owner,List.of(fact.ref()),t.plusSeconds(20),view,Purpose.READ,OWNER_WEB).size());
        }
    }

    @Test void snapshotsCannotBeResurrectedByOldAsOfWrongOwnerOrChangingUses() {
        var a=fact(1,"operatingCash","120",times(10,12,15));
        store.record(owner,List.of(a));
        var s=new Snapshot(UUID.randomUUID(),null,t.plusSeconds(25),SYSTEM,List.of(a.ref()),List.of(grant),expires);
        store.freeze(owner,s);
        assertEquals(s,store.snapshot(owner,s.id(),Purpose.DISPLAY,OWNER_WEB).orElseThrow());
        assertEquals(List.of(s.id()),store.db().dependents(owner,a.ref()));
        assertTrue(store.snapshot("other",s.id(),Purpose.DISPLAY,OWNER_WEB).isEmpty());
        assertTrue(store.snapshot(owner,s.id(),Purpose.SHARE,OWNER_WEB).isEmpty());
        assertFalse(rights.allows(owner,List.of(grant),Purpose.MODEL,"unlisted/model"));
        assertThrows(RuntimeException.class,()->store.freeze(owner,s));
        store.event(owner,a.ref(),false,UUID.randomUUID(),EvidenceStore.Event.WITHDRAW,null,times(30,35,40));
        assertTrue(store.snapshot(owner,s.id(),Purpose.DISPLAY,OWNER_WEB).isEmpty());
        assertTrue(rights.revoke(owner,grant,1));
        assertFalse(rights.revoke(owner,grant,1));
        assertTrue(store.db().load(owner,s.id()).isEmpty());
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM finance_fact WHERE owner_id=?",Integer.class,owner));
    }

    @Test void retainedTickRequiresCompleteCurrentInputsAndAllOriginalLicenses() {
        var now=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        var tick=now.minusSeconds(1);
        var day=tick.atZone(ZoneId.of("America/New_York")).toLocalDate();
        var subject=new Subject(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),"USD",day);
        var source=UUID.randomUUID();
        var policy=new SourceRights.Policy(Set.of("price","unadjustedPerShare"),
                rights.policy(rights.db().current(owner,grant).orElseThrow()).permissions(),
                "test","synthetic",0L,"quotes",5,2,10,0,600);
        rights.db().insert(new RightsMapper.Grant(owner,source,1,"longbridge","REST","US","quote","local","test",
                null,null,t,expires,json.writeValueAsString(policy)));
        var fields=Map.of("observedAt",tick.toString(),"zone","America/New_York","session","regular","price","12.3400",
                "currency","USD","tradeStatus","0","adjustment","none","delayStatus","realtime");
        var time=new InformationTime(tick,null,fields.get("zone"),null,now,now,false,null);
        var item=new ReadResult.Item(subject,tick.toString(),"SYN.US/regular",time,fields,Quality.available());
        var read=new ReadResult(UUID.randomUUID(),source,1,"longbridge",List.of(item),1,0L,List.of());
        var grants=Set.of(grant,source);
        var partial=new ReadResult(UUID.randomUUID(),source,1,"longbridge",List.of(item),1,0L,List.of("missing_group"));
        store.retainQuotes(owner,partial,grants);
        store.retainQuotes(owner,read,Set.of(source));
        var delayed=new HashMap<>(fields);
        delayed.put("delayStatus","delayed");
        var stale=new ReadResult.Item(subject,tick.toString(),"SYN.US/regular",time,delayed,Quality.available());
        store.retainQuotes(owner,new ReadResult(UUID.randomUUID(),source,1,"longbridge",List.of(stale),1,0L,List.of()),grants);
        assertTrue(store.history(owner,subject,"price",day,day,now,SYSTEM,Purpose.CALCULATE,OWNER_WEB).isEmpty());

        store.retainQuotes(owner,read,grants);
        store.retainQuotes(owner,read,grants);
        var rows=store.history(owner,subject,"price",day,day,now,SYSTEM,Purpose.CALCULATE,OWNER_WEB);
        assertEquals(1,rows.size());
        var price=rows.getFirst();
        assertEquals("12.3400",price.value());
        assertEquals(now.plusSeconds(600),price.expiresAt());
        assertEquals(tick.toString(),price.dimensions().get("corporateActionBasis"));
        assertTrue(store.resolve(owner,price.ref(),now,SYSTEM,Purpose.EXPORT,OWNER_WEB).isEmpty());
        var snapshot=new Snapshot(UUID.randomUUID(),null,now,SYSTEM,List.of(price.ref()),List.of(source),price.expiresAt());
        store.freeze(owner,snapshot);
        assertTrue(store.snapshot(owner,snapshot.id(),Purpose.DISPLAY,OWNER_WEB).isPresent());
        assertTrue(rights.revoke(owner,grant,1));
        assertTrue(store.snapshot(owner,snapshot.id(),Purpose.DISPLAY,OWNER_WEB).isEmpty());
        assertTrue(store.db().changes(owner,subject.issuerId(),0,10).isEmpty());
        assertTrue(store.resolve(owner,price.ref(),now,SYSTEM,Purpose.CALCULATE,OWNER_WEB).isEmpty());
        assertTrue(store.db().expiredOwners().contains(owner));
        store.expire(owner);
        assertTrue(store.db().load(owner,snapshot.id()).isEmpty());
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM finance_fact WHERE owner_id=?",Integer.class,owner));
    }

    @Test void issuerWithoutListingResolvesOnlyWhileTheDatedIdentifiersAreAllowed() {
        var day=LocalDate.of(2024,3,1);
        var id=UUID.randomUUID();
        var cutoff=day.plusYears(1);
        var time=times(1,2,3);
        instruments.register(owner,List.of(
                new Instruments.Identity(id,Instruments.Kind.ISSUER,"CIK","12345","Prior name","issuer",
                        "US","US",null,"USD",day,cutoff,time,"one","index 1",grant),
                new Instruments.Identity(id,Instruments.Kind.ISSUER,"CIK","0000012345","New name","issuer",
                        "US","US",null,"USD",cutoff,null,time,"two","index 2",grant)),List.of());
        var before=lookup("CIK0000012345",day,Instruments.Level.ISSUER).getFirst();
        assertEquals("Prior name",before.label());
        assertEquals(id,before.subject().issuerId());
        assertNull(before.subject().securityId());
        assertEquals("New name",lookup("12345",cutoff,Instruments.Level.ISSUER).getFirst().label());
        assertTrue(lookup("Prior name",cutoff,Instruments.Level.ISSUER).isEmpty());
        assertTrue(lookup("12345",day,Instruments.Level.LISTING).isEmpty());
        assertTrue(instruments.db().cik(owner,id,day).isEmpty());
        assertTrue(instruments.resolve(owner,"12345","US",day,t,SYSTEM,Instruments.Level.ISSUER,
                Purpose.DISPLAY,OWNER_WEB).isEmpty());
        assertTrue(rights.revoke(owner,grant,1));
        assertTrue(lookup("CIK12345",day,Instruments.Level.ISSUER).isEmpty());
        UUID reviewed=UUID.randomUUID();
        var allow=Map.of(OWNER_WEB,Decision.ALLOW);
        var policy=new SourceRights.Policy(Set.of("identity"),Map.of(Purpose.READ,allow,Purpose.DISPLAY,allow,
                Purpose.RETAIN,allow,Purpose.RETAIN_IDENTIFIER,allow,Purpose.SEND_IDENTIFIER,Map.of("sec",Decision.ALLOW)),
                "test","synthetic",0L,null,0,0,0,0,7200L);
        rights.db().insert(new RightsMapper.Grant(owner,reviewed,1,"issuer","LOCAL","US","identity","local","test",
                null,null,t,expires,json.writeValueAsString(policy)));
        instruments.register(owner,List.of(new Instruments.Identity(id,Instruments.Kind.ISSUER,"CIK","12345","Company",
                "issuer","US","US",null,"USD",day,cutoff,time,"one","index 1",reviewed)),List.of());
        var row=instruments.db().cik(owner,id,day).getFirst();
        assertEquals("12345",row.id());
        assertEquals(reviewed,row.rightsRef());
        assertTrue(instruments.db().cik(owner,id,cutoff).isEmpty());
    }

    @Test void marketAndVenueAreDatedAndNamesNeverCreateEquityLinks() {
        var start=LocalDate.of(2025,1,1);
        var cutoff=start.plusYears(1);
        var time=times(1,2,3);
        UUID issuer=UUID.randomUUID(),fund=UUID.randomUUID();
        var versions=new ArrayList<Instruments.Identity>();
        var links=new ArrayList<Instruments.Relation>();
        for (var id:List.of(issuer,fund)) versions.add(new Instruments.Identity(id,Instruments.Kind.ISSUER,
                "issuer",id.toString(),"Same name","issuer","CN","BJ",null,"CNY",start,null,time,"1","index",grant));
        for (var venue:List.of("BJ","HK","SH")) {
            String market=venue.equals("HK")?"HK":"CN";
            String currency=market.equals("HK")?"HKD":"CNY";
            String asset=venue.equals("SH")?"ETF":"stock";
            UUID stock=UUID.randomUUID(),listing=UUID.randomUUID();
            versions.add(new Instruments.Identity(stock,Instruments.Kind.SECURITY,"class",stock.toString(),"Same name",
                    asset,market,venue,null,currency,start,null,time,"1","rights",grant));
            versions.add(new Instruments.Identity(listing,Instruments.Kind.LISTING,"symbol",
                    venue.equals("HK")?"00100":"000100","Same name",asset,market,venue,currency,currency,start,
                    venue.equals("BJ")?cutoff:null,time,"1","listing",grant));
            links.add(new Instruments.Relation(stock,venue.equals("SH")?fund:issuer,Instruments.Link.CLASS_OF,null,
                    start,null,time,"1","class",grant));
            links.add(new Instruments.Relation(listing,stock,Instruments.Link.LISTS,null,start,null,time,"1","code",grant));
        }
        instruments.register(owner,versions,links);
        assertEquals(3,lookup("Same name",start,Instruments.Level.LISTING).size());
        assertEquals(2,lookup("Same name",start,Instruments.Level.ISSUER).size());
        var bj=lookup("000100.BJ",start,Instruments.Level.LISTING).getFirst();
        var hk=lookup("100.HK",start,Instruments.Level.LISTING).getFirst();
        assertEquals(bj.subject().issuerId(),hk.subject().issuerId());
        assertNotEquals(bj.subject().securityId(),hk.subject().securityId());
        for (var m:List.of(bj,hk)) {
            var subject=m.subject();
            assertEquals(issuer,subject.issuerId());
            assertNotEquals(subject.issuerId(),subject.securityId());
            assertNotEquals(subject.securityId(),subject.listingId());
            assertEquals(m,lookup(subject.listingId().toString(),start,Instruments.Level.LISTING).getFirst());
        }
        assertEquals("ETF",lookup("000100.SH",start,Instruments.Level.LISTING).getFirst().assetType());
        assertTrue(lookup("000100.BJ",cutoff,Instruments.Level.LISTING).isEmpty());
    }

    @Test void sameNameDifferentCountersAndDatedDepositaryRatios() {
        UUID issuer=UUID.randomUUID(),security=UUID.randomUUID(),underlying=UUID.randomUUID();
        var day=LocalDate.of(2024,2,1);
        var change=day.plusMonths(1);
        var time=times(1,2,3);
        var versions=new ArrayList<Instruments.Identity>();
        var links=new ArrayList<Instruments.Relation>();
        for (var id:List.of(issuer,security,underlying)) {
            var kind=id.equals(issuer)?Instruments.Kind.ISSUER:Instruments.Kind.SECURITY;
            versions.add(new Instruments.Identity(id,kind,"test",id.toString(),"Group","stock","HK","HK",null,
                    "HKD",day,null,time,"1","page 1",grant));
        }
        links.add(new Instruments.Relation(security,issuer,Instruments.Link.CLASS_OF,null,day,null,time,"1","p2",grant));
        for (int i=0;i<2;i++) {
            UUID listing=UUID.randomUUID();
            versions.add(new Instruments.Identity(listing,Instruments.Kind.LISTING,"test",i==0?"00123":"80123","Group","stock",
                    "HK","HK",i==0?"HKD":"CNY",i==0?"HKD":"CNY",day,null,time,"1","p3",grant));
            links.add(new Instruments.Relation(listing,security,Instruments.Link.LISTS,null,day,null,time,"1","p4",grant));
            links.add(new Instruments.Relation(security,underlying,Instruments.Link.REPRESENTS,BigDecimal.valueOf(i+1),
                    i==0?day:change,i==0?change:null,time,"v"+i,"p5",grant));
        }
        instruments.register(owner,versions,links);
        assertEquals(2,lookup("Group",day,Instruments.Level.LISTING).size());
        assertEquals(1,lookup("Group",day,Instruments.Level.ISSUER).size());
        assertEquals("1",lookup("123.HK",day,Instruments.Level.LISTING).getFirst().ratio());
        assertEquals("2",lookup("123.HK",change,Instruments.Level.LISTING).getFirst().ratio());
        assertTrue(lookup("123.HK",day.minusDays(1),Instruments.Level.LISTING).isEmpty());
        rights.revoke(owner,grant,1);
        assertTrue(lookup("Group",day,Instruments.Level.LISTING).isEmpty());
    }
    private List<Instruments.Match> lookup(String query,LocalDate day,Instruments.Level level) {
        return instruments.resolve(owner,query,"",day,Instant.now(),SYSTEM,level,Purpose.DISPLAY,OWNER_WEB);
    }

    @Test void receiptPathsRequireMatchingDeliveredPayloadPurposeVersionAndBusinessSuccess() {
        var db=context.getBean(ConnectorMapper.class);
        var connection=UUID.randomUUID();
        var conversation=UUID.randomUUID();
        var turn=UUID.randomUUID();
        jdbc.update("INSERT INTO app_connection(id,owner_id,name,account,endpoint,auth,status) VALUES(?,?,'f','t','https://fixture.example','NONE','READY')",connection,owner);
        jdbc.update("INSERT INTO conversation(id,owner_id,entry,title) VALUES(?,?,'CHAT','test')",conversation,owner);
        jdbc.update("""
                INSERT INTO conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,state)
                VALUES(?,?,'CHAT',1,'fixture','snapshot','{}','COMPLETED')
                """,turn,conversation);
        jdbc.update("INSERT INTO conversation_model_call(turn_id,sequence,purpose,input_cutoff,message_ids) VALUES(?,1,'INITIAL',1,'[]')",turn);
        issue(connection,"report",Set.of("/rows/0/x","/data/rows/0/x"));
        var ids=new ArrayList<UUID>();
        for (int i=0;i<3;i++) {
            UUID id=UUID.randomUUID();
            ids.add(id);
            var data=json.readTree(i==0?"{\"rows\":[{\"x\":0,\"private\":70}]}":
                    "{\"code\":"+(i==1?"0":"4001")+",\"data\":{\"rows\":[{\"x\":12,\"private\":70}]}}");
            var receipt=json.writeValueAsString(Map.of("requestId",id,"source","test","tool","report","data",data));
            jdbc.update("""
                    INSERT INTO conversation_tool_call(turn_id,step,batch_index,call_id,tool,access_version,argument_hash,operation_id,state,receipt)
                    VALUES(?,1,?,?,'connector_call',1,'test',?,'SUCCEEDED',?::jsonb)
                    """,turn,i,"call"+i,id,receipt);
            jdbc.update("""
                    INSERT INTO connector_operation(id,owner_id,conversation_id,source_turn,cutoff,connection_id,revision,kind,payload,state,result)
                    VALUES(?,?,?,?,1,?,1,'CALL','{"name":"test","tool":"report"}','RETURNED',?)
                    """,id,owner,conversation,turn,connection,data.toString());
        }
        for (int i=0;i<2;i++) {
            var data=json.readTree(db.evidence(owner,turn,ids.get(i)).orElseThrow().data());
            assertTrue(data.at(i==0?"/rows/0/x":"/data/rows/0/x").isNumber());
            assertFalse(data.toString().contains("private"));
        }
        assertTrue(db.evidence(owner,turn,ids.get(2)).isEmpty());
        assertTrue(db.evidence(owner,UUID.randomUUID(),ids.getFirst()).isEmpty());
        assertTrue(db.evidence("other",turn,ids.getFirst()).isEmpty());
        jdbc.update("UPDATE connector_operation SET created_at=now()-interval '2 days' WHERE id=?",ids.getFirst());
        assertTrue(db.evidence(owner,turn,ids.getFirst()).isEmpty());
        jdbc.update("UPDATE connector_operation SET created_at=now(),review_turn=? WHERE id=?",turn,ids.getFirst());
        assertTrue(db.evidence(owner,turn,ids.getFirst()).isEmpty());
        jdbc.update("UPDATE connector_operation SET review_turn=NULL WHERE id=?",ids.getFirst());
        assertTrue(db.evidence(owner,turn,ids.getFirst()).isPresent());
        jdbc.update("UPDATE app_connection SET version=version+1 WHERE id=?",connection);
        assertTrue(db.evidence(owner,turn,ids.getFirst()).isEmpty());
    }
}
