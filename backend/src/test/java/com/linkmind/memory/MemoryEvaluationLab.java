package com.linkmind.memory;

import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.*;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

/** Replay one arrival at a time. No oracle, benchmark IDs, intent classifier or model client. */
@EnabledIfEnvironmentVariable(named="MEMORY_LAB", matches=".+")
class MemoryEvaluationLab {
    // Observe the actual wire payload at the Java caller, independently of the Python worker.
    // LocalInference serializes a single immutable map immediately before each pipe write.
    private final List<String> dispatch=Collections.synchronizedList(new ArrayList<>());
    private final ObjectMapper json=new ObjectMapper() {
        @Override public String writeValueAsString(Object value) {
            var line=super.writeValueAsString(value);
            if (value instanceof Map<?,?> request && (request.keySet().equals(Set.of("text"))
                    || request.keySet().equals(Set.of("query","documents")))) dispatch.add(line);
            return line;
        }
    };
    private final Map<String,Boolean> checks=new LinkedHashMap<>();
    private final Map<UUID,JsonNode> saved=new LinkedHashMap<>();
    private final Map<UUID,Write> writes=new HashMap<>();
    private final Map<String,Set<String>> owners=new LinkedHashMap<>();
    private final List<Object> reads=new ArrayList<>();
    private final List<Object> scale=new ArrayList<>();
    private MemoryService memory;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private boolean models;

    @Test void replay() throws Exception {
        var home=Path.of(System.getenv("MEMORY_LAB")).toRealPath();
        var config=json.readTree(Files.readString(home.resolve("input.json")));
        int port=Integer.parseInt(System.getenv("LAB_PORT"));
        assertTrue(port>1024 && port<=65535);
        try (var pool=new HikariDataSource(); var context=new AnnotationConfigApplicationContext()) {
            pool.setJdbcUrl("jdbc:postgresql://127.0.0.1:"+port+"/linkmind_lab");
            pool.setUsername(Objects.requireNonNull(System.getenv("LAB_USER")));
            pool.setPassword(Objects.requireNonNull(System.getenv("LAB_PASSWORD")));
            pool.setMaximumPoolSize(3);
            jdbc=new JdbcTemplate(pool);
            // Refuse to migrate anything except the runner's new, empty, private cluster.
            assertTrue(Files.isSameFile(home.resolve("postgres"),
                    Path.of(jdbc.queryForObject("show data_directory",String.class))));
            assertEquals(0,jdbc.queryForObject("select count(*) from pg_tables where schemaname='public'",Integer.class));
            var migration=Flyway.configure().dataSource(pool).load().migrate();
            tx=new TransactionTemplate(new DataSourceTransactionManager(pool));
            context.registerBean(DataSource.class,()->pool);
            context.scan("com.linkmind.persistence");
            context.refresh();
            var mapper=context.getBean(MemoryMapper.class);
            memory=new MemoryService(mapper,json,"Asia/Singapore");
            models=Files.isDirectory(home.resolve("models"));
            if (models) memory.configureModels(home.resolve("models").toString());
            try {
                for (var step:config.path("steps")) {
                    if (step.has("query")) query(step);
                    else arrive(step);
                }
            } finally {
                memory.closeInference();
            }
            if (models) Files.write(home.resolve("models/dispatch"),dispatch);
            else assertTrue(dispatch.isEmpty());
            // Fresh service and database reads. No query-local cache, scoring key or stored candidate list.
            memory=new MemoryService(mapper,json,"Asia/Singapore");
            var briefs=new LinkedHashMap<String,Object>();
            for (var owner:owners.keySet()) {
                var brief=memory.background(owner);
                briefs.put(owner,Map.of("facts",brief.facts(),"prompt",brief.prompt(json),
                        "references",brief.references(json)));
            }
            LabIdentity.replay(jdbc,memory,tx,this::check,context);
            if (config.path("scale").asBoolean()) benchmark(config.path("seed").asInt());
            var report=Map.of("checks",checks,"reads",reads,"background",briefs,"writes",saved,"scale",scale,
                    "jdk",Runtime.version().toString(),"schema",migration.targetSchemaVersion,
                    "wallDate",jdbc.queryForObject("select current_date::text",String.class),
                    "pgvector",jdbc.queryForObject("select extversion from pg_extension where extname='vector'",String.class));
            Files.writeString(home.resolve("observed.json"),json.writeValueAsString(report));
        }
    }

    private void check(String name,boolean outcome) {
        assertNull(checks.put(name,outcome),name);
    }

    private record Session(String owner,UUID chat,UUID turn) {}
    private record Write(Session session,UUID op,String tool,ObjectNode args) {}

    private static OffsetDateTime day(String date) { return OffsetDateTime.parse(date+"T09:00:00+08:00"); }

    private Session session(String owner,String date) {
        var session=new Session(owner,UUID.randomUUID(),UUID.randomUUID());
        jdbc.update("insert into conversation(id,owner_id,entry,title) values(?,?,'CHAT','lab')",session.chat(),owner);
        jdbc.update("""
            insert into conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,state,created_at)
            values(?,?,'CHAT',1,'fixture','lab','{}','COMPLETED',?)
            """,session.turn(),session.chat(),day(date));
        return session;
    }

    private JsonNode invoke(Session s,UUID op,String tool,ObjectNode args) {
        return tx.execute(t->memory.execute(s.owner,s.chat,s.turn,op,"memory_"+tool,args));
    }

    private JsonNode apply(Write w) { return invoke(w.session,w.op,w.tool,w.args); }

    private void arrive(JsonNode event) {
        String owner=event.get("owner").asString(), at=event.get("at").asString(), text=event.get("text").asString();
        UUID id=UUID.fromString(event.get("source").asString());
        var s=session(owner,at);
        jdbc.update("""
            insert into conversation_message(id,conversation_id,turn_id,sequence,role,client_message_id,text,model_step,submitted_at)
            values(?,?,?,1,'user',?,?,1,?)
            """,id,s.chat,s.turn,UUID.randomUUID(),text,day(event.path("occurred").asString(at)));
        var items=owners.computeIfAbsent(owner,key->new LinkedHashSet<>());
        if (event.path("raw").asBoolean()) return;
        if (event.has("revoke")) {
            var prior=UUID.fromString(event.get("revoke").asString());
            var receipt=invoke(s,UUID.randomUUID(),"revoke_source",json.createObjectNode().put("sourceId",prior.toString()));
            assertEquals("SUCCEEDED",receipt.path("status").asString(),receipt::toString);
            check("withdrawn/operation-"+id,"NOT_AVAILABLE".equals(apply(writes.get(prior)).path("status").asString()));
            return;
        }
        var args=json.createObjectNode().put("sourceId",id.toString()).put("quote",text)
                .put("statement",text).put("validFrom",event.path("from").asString(at));
        if (event.has("until")) args.put("validUntil",event.get("until").asString());
        if (event.has("revise")) {
            var previous=saved.get(UUID.fromString(event.get("revise").asString()));
            args.put("itemId",previous.get("itemId").asString()).put("expectedRevision",previous.get("revision").asInt());
        }
        var write=new Write(s,UUID.randomUUID(),event.has("revise")?"revise":"save",args);
        writes.put(id,write);
        if (event.path("rollback").asBoolean()) {
            var abandoned=tx.execute(t->{ t.setRollbackOnly(); return apply(write); });
            assertEquals("SUCCEEDED",abandoned.path("status").asString());
            check("recovery/atomic-"+id,jdbc.queryForObject("select count(*) from memory_evidence where source_id=?",Integer.class,id)==0
                    && jdbc.queryForObject("select count(*) from memory_item where id=?",Integer.class,
                    UUID.fromString(abandoned.get("itemId").asString()))==0);
        }
        var result=apply(write);
        assertEquals("SUCCEEDED",result.path("status").asString(),result::toString);
        saved.put(id,result);
        var item=UUID.fromString(result.get("itemId").asString());
        items.add(item.toString());
        int revision=result.get("revision").asInt();
        if (event.path("retry").asBoolean() || event.path("rollback").asBoolean()) {
            check("recovery/exactly-once-"+id,result.equals(apply(write)) &&
                    jdbc.queryForObject("select count(*) from memory_evidence where source_id=?",Integer.class,id)==1);
        }
        // Verify the service's assigned ID against the source in storage before using it for later reads.
        assertEquals(1,jdbc.queryForObject("""
            select count(*) from memory_evidence e join memory_item i on i.id=e.item_id
            join memory_revision r using(item_id,revision)
            where e.source_id=? and e.item_id=? and e.revision=? and i.owner_id=? and e.quote=?
              and e.source_version=md5(?) and e.subject_scope is distinct from 'other'
              and r.state='PUBLISHED' and r.statement=?
            """,Integer.class,id,item,revision,owner,text,text,text));
        // Controlled organizer output. Prominence and the topic key are inputs. Visibility is decided by production SQL.
        if (event.path("brief").asBoolean()) jdbc.update("""
            insert into memory_topic_member(owner_id,item_id,revision,topic,cues,prominence,topic_id)
            values(?,?,?,'日常','',2,?)
            """,owner,item,revision,UUID.fromString(event.get("topicId").asString()));
        if (models) jdbc.update("insert into memory_embedding values(?,?,?,?::public.vector)",
                owner,item,revision,Objects.requireNonNull(memory.embedStatement(text),"Missing embedding"));
    }

    private void query(JsonNode step) {
        String owner=step.get("owner").asString();
        var s=session(owner,step.get("at").asString());
        var target=json.createObjectNode().put("from",step.get("date").asString());
        var output=json.createObjectNode();
        output.set("probe",step);
        // Point reads across the whole owner's history evaluate storage independently of ranking.
        // Retain complete receipts, including empty results and extra metadata, for offline auditing.
        var points=output.putObject("get");
        for (var item:owners.getOrDefault(owner,Set.of())) {
            var request=json.createObjectNode().put("itemId",item);
            request.set("targetPeriod",target);
            var result=invoke(s,UUID.randomUUID(),"get",request);
            assertEquals("SUCCEEDED",result.path("status").asString(),result::toString);
            points.set(item,result);
        }
        // Same incoming evidence, owner and text. Alternate execution order to reduce warm-cache bias.
        var order=reads.size()%2==0 ? List.of("revisions","history") : List.of("history","revisions");
        for (String kind:order) {
            var args=json.createObjectNode().put("kind",kind).put("subject","owner").put("query",step.get("query").asString());
            if (kind.equals("revisions")) args.set("targetPeriod",target);
            else args.putObject("targetPeriod").put("from","2025-01-01").put("until",step.get("until").asString());
            var start=System.nanoTime();
            var result=invoke(s,UUID.randomUUID(),"search",args);
            output.put(kind+"Ms",(System.nanoTime()-start)/1e6);
            assertEquals("SUCCEEDED",result.path("status").asString(),result::toString);
            output.set(kind,result);
        }
        // Post-hoc ablation on unchanged end states. The normal private query has no kind or date selector.
        if (step.path("terminal").asBoolean()) {
            var args=json.createObjectNode().put("query",step.get("query").asString()).put("subject","owner");
            var ordinary=invoke(s,UUID.randomUUID(),"search",args);
            assertEquals("SUCCEEDED",ordinary.path("status").asString(),ordinary::toString);
            output.set("default",ordinary);
        }
        reads.add(output);
    }

    private void benchmark(int seed) {
        var s=session("lab-noise","2025-11-30");
        // Bulk load belongs only to this separate scaling experiment. Keep the measured read unchanged.
        jdbc.execute("create table lab_load(n int,item uuid,src uuid,body text)");
        int previous=0;
        for (int size:List.of(1_000,10_000,100_000)) {
            jdbc.update("""
                insert into lab_load select n,gen_random_uuid(),gen_random_uuid(),
                    case when n<=24 then 'catalogue needle'||n||'z' else 'inventory '||md5(?::text||':'||n::text) end
                from generate_series(?,?) n
                """,seed,previous+1,size);
            jdbc.update("""
                insert into conversation_message(id,conversation_id,turn_id,sequence,role,client_message_id,text,model_step)
                select src,?,?,n,'user',gen_random_uuid(),body,1 from lab_load where n>?
                """,s.chat,s.turn,previous);
            jdbc.update("insert into memory_item(id,owner_id,current_revision) select item,?,1 from lab_load where n>?",s.owner,previous);
            jdbc.update("""
                insert into memory_revision(item_id,revision,base_revision,state,statement,valid_from)
                select item,1,0,'PUBLISHED',body,'2025-01-01'::timestamptz from lab_load where n>?
                """,previous);
            jdbc.update("insert into memory_applicability select item,1,'2025-01-01'::timestamptz,null from lab_load where n>?",previous);
            jdbc.update("""
                insert into memory_evidence(item_id,revision,source_id,source_version,quote)
                select item,1,src,md5(body),body from lab_load where n>?
                """,previous);
            jdbc.execute("analyze memory_item,memory_revision,memory_evidence,memory_applicability,conversation_message");
            previous=size;
            var times=new ArrayList<Double>();
            int correct=0;
            for (int n=1;n<=24;n++) {
                var term="needle"+n+"z";
                var args=json.createObjectNode().put("query",term).put("kind","revisions").put("subject","owner");
                args.putObject("targetPeriod").put("from","2025-11-30");
                var start=System.nanoTime();
                var hits=invoke(s,UUID.randomUUID(),"search",args).path("revisions");
                double ms=(System.nanoTime()-start)/1e6;
                if (n<=4) continue;
                times.add(ms);
                if (hits.size()==1 && ("catalogue "+term).equals(hits.path(0).path("statement").asString())) correct++;
            }
            scale.add(Map.of("size",size,"times",times,"correct",correct));
        }
    }
}
