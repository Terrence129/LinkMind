package com.linkmind.memory;

import com.linkmind.memory.dreaming.DreamingJobs;
import com.linkmind.memory.dreaming.DreamingJobsMapper;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

/** Opt in to real transactions on the project's existing demo database. All records have a new synthetic owner. */
@EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_DATABASE_TESTS", matches="1")
class MemoryStoreTest {
    private static final ObjectMapper json = new ObjectMapper();
    private static AnnotationConfigApplicationContext context;
    private static MemoryService service;
    private static TransactionTemplate transaction;
    private static JdbcTemplate jdbc;
    private final String owner = "memory-test-"+UUID.randomUUID();
    private final UUID conversation = UUID.randomUUID();
    private final UUID turn = UUID.randomUUID();

    @BeforeAll static void connect() throws Exception {
        var env=System.getenv();
        var data=new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:"+env.getOrDefault("LINKMIND_DB_PORT","5432")+"/linkmind_demo",
                env.getOrDefault("LINKMIND_DB_USER",System.getProperty("user.name")),env.getOrDefault("LINKMIND_DB_PASSWORD",""));
        var schema=env.get("LINKMIND_MEMORY_TEST_SCHEMA");
        var flyway=Flyway.configure().dataSource(data);
        if (schema!=null) {
            if (!schema.matches("memory_test_[a-f0-9]{32}")) throw new IllegalArgumentException("Invalid test schema");
            var properties=new java.util.Properties();
            properties.setProperty("currentSchema",schema);
            data.setConnectionProperties(properties);
            flyway.schemas(schema);
        }
        flyway.load().migrate();
        context=mapperContext(data);
        service=new MemoryService(context.getBean(MemoryMapper.class),json,"Asia/Singapore");
        jdbc=new JdbcTemplate(data);
        transaction=new TransactionTemplate(new DataSourceTransactionManager(data));
    }

    private static AnnotationConfigApplicationContext mapperContext(DataSource data) {
        var mapperContext = new AnnotationConfigApplicationContext();
        mapperContext.registerBean(DataSource.class, () -> data);
        mapperContext.scan("com.linkmind.persistence");
        mapperContext.refresh();
        return mapperContext;
    }
    @AfterAll static void close() { if (context!=null) context.close(); }

    @BeforeEach void privateTurn() {
        jdbc.update("INSERT INTO conversation(id,owner_id,entry,title) VALUES(?,?,'CHAT','memory regression')",conversation,owner);
        jdbc.update("""
            INSERT INTO conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,state)
            VALUES(?,?,'CHAT',1,'fixture','memory-test','{}','COMPLETED')
            """,turn,conversation);
    }
    private UUID say(String text) {
        UUID id=UUID.randomUUID();
        jdbc.update("""
            INSERT INTO conversation_message(id,conversation_id,turn_id,sequence,role,client_message_id,text,model_step)
            SELECT ?,?,?,coalesce(max(sequence),0)+1,'user',?,?,1 FROM conversation_message WHERE conversation_id=?
            """,id,conversation,turn,UUID.randomUUID(),text,conversation);
        return id;
    }
    private JsonNode run(UUID operation,String name,ObjectNode args) {
        return transaction.execute(tx->service.execute(owner,conversation,turn,operation,"memory_"+name,args));
    }
    private JsonNode run(String name,ObjectNode args) {return run(UUID.randomUUID(),name,args);}
    private ObjectNode source(UUID source,String quote) {return json.createObjectNode().put("sourceId",source.toString()).put("quote",quote);}
    private ObjectNode item(UUID item) {return json.createObjectNode().put("itemId",item.toString());}
    private UUID saved(JsonNode result) {
        assertEquals("SUCCEEDED",result.path("status").asString(),result.toString());
        return UUID.fromString(result.path("itemId").asString());
    }

    @Test void clearSharedMemoryKeepsOriginalsRejectsOldEvidenceAndAllowsNewLearning() {
        String old="Please send written updates";
        var message=say(old);
        var id=saved(run("save",source(message,old).put("statement",old)));
        jdbc.update("insert into memory_topic_member(owner_id,item_id,revision,topic,cues,prominence) values (?,?,1,'Updates','notes',2)",owner,id);
        assertFalse(service.background(owner).facts().isEmpty());
        var other=new MemoryStoreTest();
        other.privateTurn();
        var otherId=saved(other.run("save",source(other.say(old),old).put("statement",old)));
        transaction.executeWithoutResult(tx->{
            jdbc.queryForList("select memory_clear_shared(?)",owner);
            tx.setRollbackOnly();
        });
        assertFalse(service.background(owner).facts().isEmpty());
        jdbc.queryForList("select memory_clear_shared(?)",owner);
        assertTrue(service.background(owner).facts().isEmpty());
        assertEquals(old,jdbc.queryForObject("select text from conversation_message where id=?",String.class,message));
        assertEquals(0,jdbc.queryForObject("select count(*) from memory_job where owner_id=?",Integer.class,owner));
        assertEquals(0,jdbc.queryForObject("select count(*) from memory_revision where item_id=?",Integer.class,id));
        assertEquals(1,jdbc.queryForObject("select count(*) from memory_revision where item_id=?",Integer.class,otherId));
        assertNotEquals("SUCCEEDED",run("save",source(message,old).put("statement",old)).path("status").asString());
        String fresh="Call me instead";
        saved(run("save",source(say(fresh),fresh).put("statement",fresh)));
    }

    @Test void onlyTheOwnersWordsCanSupportFeedbackMemory() {
        String suggestion = "Schedule an hour", correction = "Keep my meetings to 30 minutes";
        UUID reply = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO conversation_message(id,conversation_id,turn_id,sequence,role,text,model_step)
                VALUES(?,?,?,1,'assistant',?,1)
                """,reply,conversation,turn,suggestion);
        UUID feedback = say(correction), selection = say(correction);
        jdbc.update("INSERT INTO conversation_feedback VALUES (?,?,?)",feedback,reply,"revision");
        jdbc.update("INSERT INTO conversation_quote VALUES (?,?,?,0,?,?)",selection,reply,"revision",suggestion.length(),suggestion);
        assertNotEquals("SUCCEEDED",run("save",source(selection,suggestion).put("statement",suggestion)).path("status").asString());
        var id=saved(run("save",source(selection,correction).put("statement",correction)));
        var fact=run("get",item(id)).path("revisions").get(0);
        assertEquals("owner",fact.path("quoteSpeaker").asString());
        assertEquals(correction,fact.path("quote").asString());
        assertEquals(0,run("search",json.createObjectNode().put("query",suggestion).put("kind","history"))
                .path("history").size());
        assertNotEquals("SUCCEEDED",run("save",source(feedback,suggestion).put("statement",suggestion)).path("status").asString());
        UUID original=saved(run("save",source(feedback,correction).put("statement",correction)));
        String revised="Allow forty minutes instead";
        var change=say(revised);
        jdbc.update("INSERT INTO conversation_quote VALUES (?,?,?,0,?,?)",change,reply,"revision",suggestion.length(),suggestion);
        var result=run("revise",source(change,revised).put("statement",revised).put("itemId",original.toString()).put("expectedRevision",1));
        assertEquals("SUCCEEDED",result.path("status").asString());
        assertEquals(revised,run("get",item(original)).path("revisions").get(0).path("quote").asString());
    }

    @Test void topicAndBackgroundFollowEvidenceWithoutAnExplicitRead() {
        String text="I prefer short written updates";
        UUID id=saved(run("save",source(say(text),text).put("statement",text)));
        assertTrue(service.background(owner).facts().isEmpty());
        jdbc.update("insert into memory_topic_member values (?,?,1,'Communication','briefing',2,now())",owner,id);
        var background=service.background(owner);
        assertEquals(List.of(new PersonalContext.Fact(id,1,text)),background.facts());
        assertTrue(service.background(owner+"-other").facts().isEmpty());
        var found=run("search",json.createObjectNode().put("query","briefing").put("kind","revisions"));
        assertEquals("Communication",found.path("revisions").path(0).path("topic").asString());
        var message=say("Independent conversation");
        jdbc.update("insert into conversation_background values(?,?,1)",message,id);
        assertTrue(jdbc.queryForObject("select memory_background_current(?)",Boolean.class,message));
        assertEquals("SUCCEEDED",run("forget",item(id)).path("status").asString());
        assertTrue(service.background(owner).facts().isEmpty());
        assertFalse(jdbc.queryForObject("select memory_background_current(?)",Boolean.class,message));
        assertTrue(run("search",json.createObjectNode().put("query","briefing")).path("revisions").isEmpty());
    }

    @Test void topicExpandsAcrossIndependentSourcesAndHonorsWithdrawal() {
        String one="I prepare a report", two="The editor wants charts";
        UUID anchor=saved(run("save",source(say(one),one).put("statement",one)));
        UUID sibling=saved(run("save",source(say(two),two).put("statement",two)));
        jdbc.update("insert into memory_topic_member values (?,?,1,'Report','newsletter',0,now()),(?,?,1,'Report','',0,now())",
                owner,anchor,owner,sibling);
        jdbc.update("update memory_topic_member set topic_id=? where owner_id=?",anchor,owner);
        var args=json.createObjectNode().put("query","newsletter").put("kind","revisions");
        assertEquals(2,run("search",args).path("revisions").size());
        assertEquals("SUCCEEDED",run("forget",item(sibling)).path("status").asString());
        assertEquals(1,run("search",args).path("revisions").size());
    }

    @Test void sharedEpisodeNamesakesAndWithdrawalStayScoped() {
        UUID one=UUID.randomUUID(),two=UUID.randomUUID(),project=UUID.randomUUID();
        String introduction="Lin introduced Lin to the garden project";
        UUID message=say(introduction);
        for (UUID id:List.of(one,two,project))
            jdbc.update("insert into memory_entity values(?,?)",owner,id);
        for (String statement:List.of("The first Lin hosted the introduction","The second Lin joined the project")) {
            UUID item=saved(run("save",source(message,introduction).put("statement",statement)));
            jdbc.update("""
                insert into memory_topic_member(owner_id,item_id,revision,topic,cues,prominence,entities_reviewed,episode_id,experience)
                values(?,?,1,'Introduction','',0,true,?,'I remember the introduction')
                """,owner,item,message);
            int mention=0;
            for (UUID id:List.of(one,two,project))
                jdbc.update("insert into memory_entity_ref values(?,?,1,?,?,?,ARRAY[?],?,'direct')",
                        owner,item,++mention,id,id.equals(project)?"Garden":"Lin",id.equals(project)?"project":"person",
                        id.equals(one)?"host":"guest");
        }
        var page=service.overview(owner,null,null,one,0);
        assertEquals(3,service.overview(owner,null,null,0).path("profiles").size());
        assertEquals(1,page.path("profiles").size());
        for (var profile:page.path("profiles")) assertEquals(1,profile.path("episodes").asInt());
        assertEquals(2,page.path("revisions").size());
        for (var edge:page.path("revisions")) {
            assertEquals(3,edge.path("entities").size());
            assertTrue(edge.path("entities").valueStream().allMatch(e->e.path("via").asString().equals("subject")));
            assertTrue(edge.path("entities").valueStream().allMatch(e->e.path("kinds").size()==1));
            assertEquals(3,edge.path("entities").valueStream().map(e->e.path("id").asString()).distinct().count());
        }
        assertEquals(1,page.path("experiences").size());
        assertTrue(service.overview(owner+"-other",null,null,one,0).path("revisions").isEmpty());
        assertEquals("SUCCEEDED",run("revoke_source",source(message,introduction)).path("status").asString());
        assertTrue(service.overview(owner,null,null,project,0).path("profiles").isEmpty());
    }

    @Test void conflictRequiresTwoLiveAccountsInOneTopic() {
        String a="A says the meeting starts at eight", b="B says the meeting starts at nine";
        UUID first=saved(run("save",source(say(a),a).put("statement",a)));
        UUID second=saved(run("save",source(say(b),b).put("statement",b)));
        jdbc.update("""
            INSERT INTO memory_topic_member(owner_id,item_id,revision,topic,cues,prominence,topic_id,related)
            VALUES(?,?,1,'Meeting','',0,?,jsonb_build_array(jsonb_build_object('item',?::uuid,'revision',1,'conflict',true))),
                  (?,?,1,'Meeting','',0,?,'[]')
            """,owner,first,first,second,owner,second,first);
        var args=json.createObjectNode().put("topicId",first.toString());
        var facts=run("list",args).path("revisions");
        assertEquals(2,facts.size());
        for (var fact:facts) assertEquals(1,fact.path("conflictsWith").size());
        say("Forget the first report"); // The last message is the instruction, excluded from future evidence.
        assertEquals("SUCCEEDED",run("forget",item(first)).path("status").asString());
        var surviving=run("list",args).path("revisions");
        assertEquals(1,surviving.size());
        assertFalse(surviving.get(0).has("conflictsWith"));
    }

    @Test void relatedPagesFollowLiveRevisionsAndEvidence() {
        String first="We met at the garden", second="The garden is near the library";
        UUID person=saved(run("save",source(say(first),first).put("statement",first)));
        UUID garden=saved(run("save",source(say(second),second).put("statement",second)));
        jdbc.update("""
            INSERT INTO memory_topic_member(owner_id,item_id,revision,topic,cues,prominence,topic_id,related)
            VALUES(?,?,1,'Meeting','',0,?,jsonb_build_array(jsonb_build_object('item',?::uuid,'revision',1))),
                  (?,?,1,'Garden','',0,?,'[]')
            """,owner,person,person,garden,owner,garden,garden);
        var page=service.overview(owner,null,person,0);
        assertTrue(page.path("profiles").isArray());
        assertEquals(2,page.path("topics").size());
        for (var topic:page.path("topics")) assertEquals(1,topic.path("related").size());
        assertEquals(1,page.path("revisions").size());
        assertEquals(garden.toString(),page.path("revisions").get(0).path("relatedTopicIds").get(0).asString());
        assertEquals(first,page.path("experiences").path(0).path("quote").asString());
        assertTrue(service.overview(owner+"-other",null,person,0).path("experiences").isEmpty());
        assertTrue(run("list",json.createObjectNode().put("topicId",UUID.randomUUID().toString())).path("revisions").isEmpty());
        assertEquals("SUCCEEDED",run("forget",item(garden)).path("status").asString());
        var remaining=service.overview(owner,null,garden,0);
        assertEquals(1,remaining.path("topics").size());
        assertTrue(remaining.path("topics").path(0).path("related").isEmpty());
        assertTrue(remaining.path("experiences").isEmpty());
    }

    @Test void historicalIndexingRequiresAnExplicitOwnerAndModelAndDoesNotRepeat() {
        String text="I host a weekly workshop";
        UUID id=saved(run("save",source(say(text),text).put("statement",text)));
        jdbc.update("update memory_job set completed_at=now() where item_id=?",id);
        String queue="select memory_queue_topics(?,?,'fixture','memory-test',1)";
        assertThrows(org.springframework.dao.DataAccessException.class,
                ()->jdbc.queryForObject(queue,Integer.class,owner+"-other",turn));
        assertEquals(1,jdbc.queryForObject(queue,Integer.class,owner,turn));
        assertEquals(0,jdbc.queryForObject(queue,Integer.class,owner,turn));
        assertTrue(jdbc.queryForObject("select topic_only from memory_job where item_id=?",Boolean.class,id));
    }

    @Test void reviewRespectsOwnerModelAgeAndBudget() {
        String text="Workshop equipment";
        UUID id=saved(run("save",source(say(text),text).put("statement",text)));
        jdbc.update("update memory_job set completed_at=now() where item_id=?",id);
        jdbc.update("insert into memory_topic_member values (?,?,1,'Workshop','',0,now())",owner,id);
        jdbc.update("update memory_topic_member set entities_reviewed=true where item_id=?",id);
        String poll="select memory_schedule_reviews(array[?]::text[])";
        assertEquals(0,jdbc.queryForObject(poll,Integer.class,owner));
        jdbc.update("insert into memory_topic_review values (?,?,'fixture','other',2,1,now())",owner,turn);
        assertEquals(0,jdbc.queryForObject(poll,Integer.class,owner));
        jdbc.update("update memory_topic_review set model='memory-test' where owner_id=?",owner);
        assertEquals(0,jdbc.queryForObject(poll,Integer.class,owner));
        jdbc.update("update memory_topic_member set organized_at=now()-interval '31 days' where item_id=?",id);
        jdbc.update("update memory_topic_review set next_batch=now() where owner_id=?",owner);
        assertEquals(0,jdbc.queryForObject(poll,Integer.class,owner+"-other"));
        assertEquals(1,jdbc.queryForObject(poll,Integer.class,owner));
        assertEquals(0,jdbc.queryForObject(poll,Integer.class,owner));
        assertEquals(0,jdbc.queryForObject("select remaining from memory_topic_review where owner_id=?",Integer.class,owner));
        assertTrue(jdbc.queryForObject("select topic_only from memory_job where item_id=?",Boolean.class,id));
    }

    @Test void aWeakOverlapAloneCannotEstablishAnAnswer() {
        String text="灯具包装入库";
        saved(run("save",source(say(text),text).put("statement",text)));
        var answer=run("search",json.createObjectNode().put("query","灯具是谁供应的"));
        assertTrue(answer.path("revisions").isEmpty());
        assertTrue(answer.path("history").isEmpty());
        assertTrue(answer.has("searchFeedback"));
    }

    @Test @EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_MODELS",matches=".+")
    void localSemanticSearchCrossesLanguagesAndRechecksWithdrawal() {
        var local=new MemoryService(context.getBean(MemoryMapper.class),json,"Asia/Singapore");
        local.configureModels(System.getenv("LINKMIND_MEMORY_MODELS"));
        try {
            String text="青岚气象站项目的备用电源采用磷酸铁锂电池";
            UUID id=saved(run("save",source(say(text),text).put("statement",text)));
            String vector=local.embedStatement(text);
            assertNotNull(vector);
            jdbc.update("""
                insert into memory_embedding(owner_id,item_id,revision,e5_small_v1)
                values(?,?,1,?::public.vector)
                """,owner,id,vector);
            var query=json.createObjectNode().put("query","What powers the weather station in a blackout?").put("kind","revisions");
            var hit=transaction.execute(tx->local.execute(owner,conversation,turn,UUID.randomUUID(),"memory_search",query));
            assertEquals(text,hit.path("revisions").path(0).path("statement").asString(),hit.toString());
            assertEquals("SUCCEEDED",run("forget",item(id)).path("status").asString());
            var gone=transaction.execute(tx->local.execute(owner,conversation,turn,UUID.randomUUID(),"memory_search",query));
            assertTrue(gone.path("revisions").isEmpty());
        } finally { local.closeInference(); }
    }

    @Test void currentBriefNeverTruncatesOrSurfacesExpiredAndOnDemandFacts() {
        for (int rank=0;rank<=2;rank++) {
            String text="A statement "+rank;
            UUID id=saved(run("save",source(say(text),text).put("statement",text)));
            jdbc.update("insert into memory_topic_member values (?,?,1,'Notes','',?,now())",owner,id,rank);
            if(rank==1) jdbc.update("update memory_revision set created_at=now()-interval '40 days' where item_id=?",id);
        }
        var rows=service.background(owner).facts();
        assertEquals(1,rows.size());
        assertEquals("A statement 2",rows.getFirst().statement());
        assertTrue(PersonalContext.select(rows,5,json).facts().isEmpty());
    }

    @Test void listsCurrentSupportedMemoriesAcrossPages() {
        assertTrue(run("list",json.createObjectNode()).path("revisions").isEmpty());
        var expected = new java.util.HashSet<String>();
        for (int i = 0; i < 13; i++) {
            String fact = "Inventory item "+i;
            expected.add(saved(run("save",source(say(fact),fact).put("statement",fact))).toString());
        }
        String revoked = "Withdraw this source";
        UUID revokedSource = say(revoked);
        saved(run("save",source(revokedSource,revoked).put("statement",revoked)));
        assertEquals("SUCCEEDED",run("revoke_source",source(revokedSource,revoked)).path("status").asString());
        String forgotten = "Forget this item";
        UUID forgottenSource = say(forgotten);
        UUID forgottenItem = saved(run("save",source(forgottenSource,forgotten).put("statement",forgotten)));
        assertEquals("SUCCEEDED",run("forget",item(forgottenItem)).path("status").asString());
        String expired = "A past fact";
        saved(run("save",source(say(expired),expired).put("statement",expired)
                .put("validFrom","2000-01-01").put("validUntil","2001-01-01")));

        var first = run("list",json.createObjectNode());
        assertEquals(12,first.path("revisions").size());
        String cursor = first.path("nextAfterItemId").asString();
        assertEquals(first.path("revisions").get(11).path("itemId").asString(),cursor);
        var second = run("list",json.createObjectNode().put("afterItemId",cursor));
        assertEquals(1,second.path("revisions").size());
        assertFalse(second.has("nextAfterItemId"));
        for (var page : List.of(first,second)) {
            for (var row : page.path("revisions")) {
                assertTrue(expected.remove(row.path("itemId").asString()),row.toString());
                assertTrue(row.hasNonNull("sourceId") && row.hasNonNull("quote"),row.toString());
            }
        }
        assertTrue(expected.isEmpty());
        assertEquals("INVALID",run("list",json.createObjectNode().put("afterItemId","bad cursor")).path("status").asString());
        assertEquals("NOT_AVAILABLE",service.execute("other-owner",conversation,turn,UUID.randomUUID(),"memory_list",
                json.createObjectNode()).path("status").asString());
    }

    @Test void directPublicationKeepsOriginalRangeAcrossSearchSplits() {
        String instruction="请保留原始约束。";
        String full="Keep config.py and the build file unchanged.";
        UUID message=say(instruction+full);
        var args=source(message,full).put("statement","The configuration and build files must stay unchanged");
        UUID approved=saved(run("save",args));
        assertEquals(1,run("get",item(approved)).path("revisions").size());
        assertEquals(instruction.codePointCount(0,instruction.length()),jdbc.queryForObject(
            "select start_offset from memory_visible_reference where owner_id=? and source_id=? and quote=?",Integer.class,owner,message,full));
        say("Forget the file restriction");
        assertEquals("SUCCEEDED",run("forget",source(message,"py and the build file unchanged.")).path("status").asString());
        assertTrue(run("get",item(approved)).path("revisions").isEmpty());
        assertEquals(1,run("get",source(message,instruction)).path("history").size());
    }

    @Test void changesAndCorroborationNeedAnExistingIdentity() {
        String first="交付日定为周二";
        var existing=saved(run("save",source(say(first),first).put("statement",first).put("relationship","independent")));
        String correction="之后提前一天";
        var proposal=source(say(correction),correction).put("statement","交付日改为周一");
        for (String relation:List.of("replacement","corroboration")) {
            var response=run("save",proposal.put("relationship",relation));
            assertEquals("INVALID",response.path("status").asString());
            assertFalse(response.has("itemId"));
        }
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM memory_item WHERE owner_id=?",Integer.class,owner));
        var changed=run("revise",proposal.put("itemId",existing.toString()).put("expectedRevision",1));
        assertEquals(existing,saved(changed));
        assertEquals(2,changed.path("revision").asInt());
    }

    @Test void fillSearchResultsPastRevokedHighRankingMatches() {
        var eligible=new java.util.HashSet<String>();
        for (int i=0;i<12;i++) {
            String body="Warehouse bay "+i;
            eligible.add(saved(run("save",source(say(body),body).put("statement",body))).toString());
        }
        for (int i=0;i<26;i++) {
            String body="Warehouse inventory pallet "+i;
            UUID message=say(body);
            saved(run("save",source(message,body).put("statement",body)));
            run("revoke_source",source(message,body));
        }
        var result=run("search",json.createObjectNode().put("kind","revisions").put("query","warehouse inventory pallet"));
        var returned=new java.util.HashSet<String>();
        for (JsonNode row:result.path("revisions")) returned.add(row.path("itemId").asString());
        assertEquals(eligible,returned);
    }

    @Test void forgetUnpublishedHistoryAndRetainNeighbor() {
        UUID id=say("Replaced a cable.Independent warranty reference.");
        assertEquals(1,run("get",source(id,"Replaced a cable")).path("history").size());
        say("Forget the repair procedure");
        assertEquals("SUCCEEDED",run("forget",source(id,"Replaced a cable")).path("status").asString());
        assertTrue(run("get",source(id,"Replaced a cable")).path("history").isEmpty());
        assertEquals(1,run("get",source(id,"Independent warranty")).path("history").size());
        assertFalse(service.sources(owner,turn).toString().contains("Replaced a cable"));
        assertTrue(jdbc.queryForObject("SELECT text FROM conversation_message WHERE id=?",String.class,id).contains("Replaced a cable"));
    }

    @Test void sourceWindowFindsTheNeighboringFactAndRechecksItsOwnWithdrawal() {
        String subject="我正在修复珐琅花器。",detail="下一件先做雾蓝色底。";
        UUID source=say(subject+detail);
        say("这次的珐琅花器先做什么？");
        var query=json.createObjectNode().put("kind","history").put("query","珐琅花器");
        var before=run("search",query);
        assertTrue(before.path("history").toString().contains(detail),before.toString());
        assertEquals("SUCCEEDED",run("forget",source(source,detail)).path("status").asString());
        var after=run("search",query);
        assertFalse(after.path("history").toString().contains(detail),after.toString());
        assertTrue(after.path("history").toString().contains(subject),after.toString());
    }

    @Test void passageFeedbackRespectsCurrentSourceAndRevocation() {
        UUID id=say("Keep Thursday free.Private reason.");
        var proposal=source(id,"Keep Thursday free.Private reason.").put("statement","Keep Thursday free");
        UUID combined=saved(run("save",proposal));
        assertEquals(1,run("get",item(combined)).path("revisions").size());
        assertEquals("SUCCEEDED",run("forget",source(id,"Private reason.")).path("status").asString());
        assertFalse(run("save",proposal).toString().contains("Private reason"));
        assertFalse(run("save",proposal.put("sourceId",UUID.randomUUID().toString())).has("eligiblePassages"));
        var found=run("search",json.createObjectNode().put("query","Thursday").put("kind","all"));
        assertTrue(found.has("revisions") && found.has("history"));
        jdbc.update("UPDATE conversation_message SET submitted_at='2026-05-04 17:00:00+00' WHERE id=?",id);
        String clock=service.sourceClock(owner,turn,List.of(id));
        assertTrue(clock.contains("2026-05-05T01:00+08:00"),clock);
        assertTrue(clock.contains("Asia/Singapore"),clock);
    }

    @Test void readWindowFollowsTheMatchAndRequiresLiveVersionForPaging() {
        UUID id=say("甲".repeat(3200)+"冬至样张"+"乙".repeat(2300)+"末页凭据");
        var query=json.createObjectNode().put("query","冬至样张").put("kind","history");
        var hit=run("search",query).path("history").get(0);
        assertTrue(hit.path("quote").asString().contains("冬至样张"));
        assertTrue(hit.path("offset").asInt()>0);
        var page=source(id,hit.path("quote").asString()).put("fragment",hit.path("fragment").asInt())
                .put("sourceVersion",hit.path("sourceVersion").asString()).put("offset",hit.path("nextOffset").asInt());
        assertTrue(run("get",page).path("history").get(0).path("quote").asString().endsWith("末页凭据"));
        assertTrue(run("get",page.deepCopy().put("sourceVersion","stale")).path("history").isEmpty());
        assertEquals("SUCCEEDED",run("forget",source(id,"冬至样张")).path("status").asString());
        assertTrue(run("get",page).path("history").isEmpty());
    }

    @Test void concurrentWritesAndIndependentEvidence() throws Exception {
        UUID source=say("Thursday evening works");
        ObjectNode proposal=source(source,"Thursday evening").put("statement","Thursday evening works");
        UUID operation=UUID.randomUUID();
        var barrier=new CyclicBarrier(2);
        Callable<JsonNode> task=()->{barrier.await();return run(operation,"save",proposal);};
        List<JsonNode> receipts=new ArrayList<>();
        try (var pool=Executors.newFixedThreadPool(2)) {
            for (var result:pool.invokeAll(List.of(task,task))) receipts.add(result.get());
        }
        UUID item=saved(receipts.getFirst());
        assertEquals(receipts.getFirst(),receipts.getLast());
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM memory_revision WHERE item_id=?",Integer.class,item));
        assertEquals("CONFLICT",run(operation,"save",proposal.deepCopy().put("statement","Different")).path("status").asString());
        UUID second=say("Thursday evening confirmed again");
        assertEquals("SUCCEEDED",run("support",source(second,"Thursday evening").put("itemId",item.toString()).put("expectedRevision",1)).path("status").asString());
        assertEquals(2,jdbc.queryForObject("SELECT count(distinct source_id) FROM memory_evidence WHERE item_id=?",Integer.class,item));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM memory_revision WHERE item_id=?",Integer.class,item));
        run("revoke_source",source(source,"Thursday evening"));
        assertEquals("NOT_AVAILABLE",run(operation,"save",proposal).path("status").asString());
        assertEquals(1,run("get",item(item)).path("revisions").size());
        run("revoke_source",source(second,"Thursday evening"));
        assertTrue(run("get",item(item)).path("revisions").isEmpty());
    }

    @Test void revokeRacingCorrectionCannotLeaveReadableEvidence() throws Exception {
        String initial="Morning session";
        UUID item=saved(run("save",source(say(initial),initial).put("statement",initial)));
        String amended="Afternoon session";
        UUID replacement=say(amended);
        var update=source(replacement,amended).put("statement",amended).put("itemId",item.toString()).put("expectedRevision",1);
        var gate=new CyclicBarrier(2);
        try (var pool=Executors.newFixedThreadPool(2)) {
            var revise=pool.submit(()->{gate.await();return run("revise",update);});
            var revoke=pool.submit(()->{gate.await();return run("revoke_source",source(replacement,amended));});
            assertTrue(List.of("SUCCEEDED","NOT_AVAILABLE").contains(revise.get().path("status").asString()));
            assertEquals("SUCCEEDED",revoke.get().path("status").asString());
        }
        assertFalse(run("get",item(item)).toString().contains(amended));
    }

    @Test void concurrentCorrectionsAndRollbackPreserveVersionAndCoverage() throws Exception {
        String first="Hold the afternoon";
        UUID item=saved(run("save",source(say(first),first).put("statement",first)));
        var proposals=new ArrayList<ObjectNode>();
        for (String next:List.of("Use the morning","Use the evening")) {
            proposals.add(source(say(next),next).put("statement",next).put("expectedRevision",1).put("itemId",item.toString()));
        }
        var gate=new CyclicBarrier(2);
        try (var pool=Executors.newFixedThreadPool(2)) {
            var calls=proposals.stream().<Callable<String>>map(proposal->()->{
                gate.await();
                return run("revise",proposal).path("status").asString();
            }).toList();
            var states=new ArrayList<String>();
            for(var future:pool.invokeAll(calls)) states.add(future.get());
            assertTrue(states.containsAll(List.of("SUCCEEDED","CONFLICT")),states.toString());
        }
        var lookup=item(item);
        lookup.putObject("targetPeriod").put("from",LocalDate.now().plusDays(1).toString());
        var before=run("get",lookup);
        var operation=UUID.randomUUID();
        transaction.executeWithoutResult(tx->{
            assertEquals("SUCCEEDED",run(operation,"revise",proposals.getFirst().put("expectedRevision",2)).path("status").asString());
            tx.setRollbackOnly();
        });
        assertEquals(before,run("get",lookup));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM memory_operation WHERE operation_id=?",Integer.class,operation));
    }

    @Test void migrateEntityArraysAndKeepUnknownDistinctFromEmpty() {
        var data=(DriverManagerDataSource)context.getBean(DataSource.class);
        String schema="mem_upgrade_"+UUID.randomUUID().toString().replace("-","");
        var scoped=new DriverManagerDataSource(data.getUrl()+"?currentSchema="+schema,data.getUsername(),data.getPassword());
        var legacy=new JdbcTemplate(scoped);
        jdbc.execute("CREATE SCHEMA "+schema);
        try {
            Flyway.configure().dataSource(scoped).defaultSchema(schema).target("107").load().migrate();
            var item=UUID.randomUUID();
            var id=UUID.randomUUID();
            legacy.update("INSERT INTO memory_item(id,owner_id,current_revision) VALUES(?,?,3)",item,owner);
            legacy.update("""
                    INSERT INTO memory_revision(item_id,revision,base_revision,state,statement,valid_from)
                    SELECT ?,n,n-1,'PUBLISHED','多福是我家的狗',now() FROM generate_series(1,3) n
                    """,item);
            legacy.update("""
                    INSERT INTO memory_topic_member(owner_id,item_id,revision,topic,cues,prominence,entities,episode_id)
                    SELECT ?,?,n,'多福','',0,CASE n WHEN 1 THEN jsonb_build_array(
                        jsonb_build_object('id',?::uuid,'label','多福','kind','pet','role','宠物','basis','direct'),
                        jsonb_build_object('id',gen_random_uuid(),'label','本人','kind','owner','role','主人','basis','direct'))
                        WHEN 2 THEN '[]'::jsonb END,? FROM generate_series(1,3) n
                    """,owner,item,id,turn);
            Flyway.configure().dataSource(scoped).defaultSchema(schema).load().migrate();
            assertEquals(List.of(true,true,false),legacy.queryForList(
                    "select entities_reviewed from memory_topic_member order by revision",Boolean.class));
            assertEquals(2,legacy.queryForObject("select count(*) from memory_entity_ref",Integer.class));
            assertEquals(id,legacy.queryForObject("""
                    select entity_id from memory_entity_ref join memory_topic_member using(owner_id,item_id,revision)
                    where mention=1 and revision=1 and kinds=ARRAY['pet'] and role='宠物' and basis='direct' and episode_id=?
                    """,UUID.class,turn));
            assertTrue(legacy.queryForObject("select entity_id=md5(owner_id||'/owner')::uuid from memory_entity_ref where mention=-1",Boolean.class));
            assertEquals(0,legacy.queryForObject("""
                    select count(*) from pg_constraint where conrelid='memory_entity_ref'::regclass and contype='f'
                    """,Integer.class));
            try (var upgraded=mapperContext(scoped)) {
                var sql=new org.mybatis.spring.SqlSessionTemplate(upgraded.getBean(org.apache.ibatis.session.SqlSessionFactory.class));
                var insert="com.linkmind.memory.dreaming.MemoryOrganizerMapper.insertMentions";
                var rows="""
                        [{"mention":1,"id":"%s","label":"多福","kinds":["dog"],"role":"宠物","basis":"direct"}]
                        """.formatted(id);
                assertEquals(0,sql.insert(insert,java.util.Map.of("owner","other","item",item,"revision",2,"entities",rows)));
                assertEquals(0,sql.insert(insert,java.util.Map.of("owner",owner,"item",item,"revision",4,"entities",rows)));
                assertEquals(1,sql.insert(insert,java.util.Map.of("owner",owner,"item",item,"revision",2,"entities",rows)));
                assertEquals(0,legacy.queryForObject("select count(*) from memory_entity where owner_id='other'",Integer.class));
            }
        } finally {
            jdbc.execute("DROP SCHEMA "+schema+" CASCADE");
        }
    }

    @Test void migrateLegacyMemoryWithEvidenceAndGrant() {
        var data=(DriverManagerDataSource)context.getBean(DataSource.class);
        String schema="mem_upgrade_"+UUID.randomUUID().toString().replace("-","");
        var scoped=new DriverManagerDataSource(data.getUrl()+"?currentSchema="+schema,data.getUsername(),data.getPassword());
        var legacy=new JdbcTemplate(scoped);
        jdbc.execute("CREATE SCHEMA "+schema);
        try {
            Flyway.configure().dataSource(scoped).defaultSchema(schema).target("15").load().migrate();
            String body="可以公开周三时段";
            var source=UUID.randomUUID();
            var item=UUID.randomUUID();
            var grant=UUID.randomUUID();
            var audience=UUID.randomUUID();
            legacy.update("INSERT INTO memory_audience(id,owner_id,label) VALUES(?,?,?)",audience,owner,"legacy draft");
            legacy.update("INSERT INTO conversation(id,owner_id,entry,title) VALUES(?,?,'CHAT','旧版样本')",conversation,owner);
            legacy.update("INSERT INTO conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,state) VALUES(?,?,'CHAT',1,'fixture','upgrade','{}','COMPLETED')",turn,conversation);
            legacy.update("INSERT INTO conversation_message(id,conversation_id,turn_id,sequence,role,client_message_id,text,model_step) VALUES(?,?,?,1,'user',gen_random_uuid(),?,1)",source,conversation,turn,body);
            legacy.update("INSERT INTO memory_item(id,owner_id,current_revision) VALUES(?,?,1)",item,owner);
            legacy.update("INSERT INTO memory_revision(item_id,revision,base_revision,state,statement,fields,valid_from) VALUES(?,1,0,'PUBLISHED',?,jsonb_build_object('time',?::text),now())",item,body,"周三");
            legacy.update("INSERT INTO memory_applicability VALUES(?,1,now(),null)",item);
            legacy.update("INSERT INTO memory_evidence(item_id,revision,source_id,source_version,quote) VALUES(?,1,?,md5(?),?)",item,source,body,body);
            legacy.update("INSERT INTO memory_grant(id,owner_id,item_id,audience_id,field_name,revision,continuous,source_id,source_version) VALUES(?,?,?,?,'time',1,true,?,md5(?))",
                    grant,owner,item,audience,source,body);
            Flyway.configure().dataSource(scoped).defaultSchema(schema).load().migrate();
            assertEquals(body,legacy.queryForObject("""
                    SELECT r.statement FROM memory_supported_revision r JOIN memory_evidence e USING(item_id,revision)
                    JOIN memory_grant g ON g.item_id=r.item_id AND g.source_version=e.source_version
                    WHERE r.item_id=? AND r.owner_id=? AND e.source_id=? AND g.id=? AND g.continuous AND NOT g.revoked AND g.purpose='draft' AND g.expires_at IS NULL
                    """,String.class,item,owner,source,grant));
            legacy.update("INSERT INTO memory_source_exclusion(owner_id,source_id,scope,operation_id,revoked_at) VALUES(?,?,'SOURCE',?,now())",
                    owner,source,UUID.randomUUID());
            assertEquals(0,legacy.queryForObject("SELECT count(*) FROM memory_supported_revision WHERE item_id=?",Integer.class,item));
        } finally {
            jdbc.execute("DROP SCHEMA "+schema+" CASCADE");
        }
    }

    @Test void upgradePrivateReviewsWithUnrecordedContextWithoutLosingIndependentEvidence() {
        var data=(DriverManagerDataSource)context.getBean(DataSource.class);
        String schema="mem_upgrade_"+UUID.randomUUID().toString().replace("-","");
        var scoped=new DriverManagerDataSource(data.getUrl()+"?currentSchema="+schema,data.getUsername(),data.getPassword());
        var legacy=new JdbcTemplate(scoped);
        jdbc.execute("CREATE SCHEMA "+schema);
        try {
            Flyway.configure().dataSource(scoped).defaultSchema(schema).target("31").load().migrate();
            legacy.update("INSERT INTO conversation(id,owner_id,entry,title) VALUES(?,?,'CHAT','legacy provenance')",conversation,owner);
            var items=new ArrayList<UUID>();
            for (String body:List.of("底色采用青灰","这次的卡片沿用原样","背面印制页码")) {
                var origin=UUID.randomUUID();
                var sourceTurn=UUID.randomUUID();
                var item=UUID.randomUUID();
                boolean derived=items.size()==1;
                items.add(item);
                legacy.update("""
                    INSERT INTO conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,state)
                    VALUES(?,?,'CHAT',?,'fixture','upgrade','{}','COMPLETED')
                    """,sourceTurn,conversation,items.size());
                legacy.update("""
                    INSERT INTO conversation_message(id,conversation_id,turn_id,sequence,role,client_message_id,text,model_step)
                    VALUES(?,?,?,?,'user',gen_random_uuid(),?,1)
                    """,origin,conversation,sourceTurn,items.size(),body);
                legacy.update("INSERT INTO memory_dream_job(turn_id,owner_id,completed_at,proposal_count) VALUES(?,?,now(),1)",sourceTurn,owner);
                legacy.update("INSERT INTO memory_item(id,owner_id,current_revision) VALUES(?,?,1)",item,owner);
                legacy.update("""
                    INSERT INTO memory_revision(item_id,revision,base_revision,state,statement,valid_from,created_at)
                    VALUES(?,1,0,'PUBLISHED',?,now(),now()-interval '1 day'+?*interval '1 second')
                    """,item,derived ? "新版卡片底色青灰" : body,items.size());
                legacy.update("INSERT INTO memory_evidence(item_id,revision,source_id,source_version,quote) VALUES(?,1,?,md5(?),?)",item,origin,body,body);
            }
            Flyway.configure().dataSource(scoped).defaultSchema(schema).load().migrate();
            assertEquals(3,legacy.queryForObject("SELECT count(*) FROM memory_supported_revision",Integer.class));
            assertEquals(1,legacy.queryForObject("SELECT count(*) FROM memory_social_context_dependency WHERE item_id=?",Integer.class,items.get(1)));
            legacy.update("UPDATE memory_item SET forgotten=true WHERE id=?",items.getFirst());
            assertEquals(List.of(items.getLast()),legacy.queryForList("SELECT item_id FROM memory_supported_revision",UUID.class));
        } finally {
            jdbc.execute("DROP SCHEMA "+schema+" CASCADE");
        }
    }

    @Test void directMemoryUpgradeKeepsOldCandidatesAsHistoryAndClearsThePreparedReview() {
        var data=(DriverManagerDataSource)context.getBean(DataSource.class);
        String schema="mem_upgrade_"+UUID.randomUUID().toString().replace("-","");
        var scoped=new DriverManagerDataSource(data.getUrl()+"?currentSchema="+schema,data.getUsername(),data.getPassword());
        var legacy=new JdbcTemplate(scoped);
        UUID candidate=UUID.randomUUID(),origin=UUID.randomUUID();
        String body="交接地点尚未确定。";
        jdbc.execute("CREATE SCHEMA "+schema);
        try {
            Flyway.configure().dataSource(scoped).defaultSchema(schema).target("40").load().migrate();
            legacy.update("INSERT INTO conversation(id,owner_id,entry,title) VALUES(?,?,'CHAT','legacy candidate')",conversation,owner);
            legacy.update("""
                    INSERT INTO conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,state)
                    VALUES(?,?,'CHAT',1,'fixture','upgrade','{}','COMPLETED')
                    """,turn,conversation);
            legacy.update("""
                    INSERT INTO conversation_message(id,conversation_id,turn_id,sequence,role,client_message_id,text,model_step)
                    VALUES(?,?,?,1,'user',gen_random_uuid(),?,1)
                    """,origin,conversation,turn,body);
            legacy.update("INSERT INTO memory_item(id,owner_id) VALUES(?,?)",candidate,owner);
            legacy.update("""
                    INSERT INTO memory_revision(item_id,revision,base_revision,state,statement,valid_from)
                    VALUES(?,1,0,'PENDING',?,now())
                    """,candidate,body);
            legacy.update("INSERT INTO memory_evidence(item_id,revision,source_id,source_version,quote) VALUES(?,1,?,md5(?),?)",
                    candidate,origin,body,body);
            legacy.update("INSERT INTO memory_dream_job(turn_id,owner_id,prepared_review) VALUES(?,?,jsonb_build_object('checks','{}'::jsonb))",turn,owner);

            Flyway.configure().dataSource(scoped).defaultSchema(schema).load().migrate();
            assertEquals("PENDING",legacy.queryForObject("SELECT state FROM memory_revision WHERE item_id=?",String.class,candidate));
            assertEquals(0,legacy.queryForObject("SELECT count(*) FROM memory_applicability WHERE item_id=?",Integer.class,candidate));
            assertNull(legacy.queryForObject("SELECT prepared_analysis::text FROM memory_job WHERE turn_id=?",String.class,turn));
        } finally {
            jdbc.execute("DROP SCHEMA "+schema+" CASCADE");
        }
    }

    @Test void consolidateV42KeepsImportReceiptsRedirectsAndExclusions() {
        var data=(DriverManagerDataSource)context.getBean(DataSource.class);
        String schema="mem_upgrade_"+UUID.randomUUID().toString().replace("-","");
        var scoped=new DriverManagerDataSource(data.getUrl()+"?currentSchema="+schema,data.getUsername(),data.getPassword());
        var legacy=new JdbcTemplate(scoped);
        var flyway=Flyway.configure().dataSource(scoped).defaultSchema(schema);
        var importId=UUID.randomUUID();
        var source=UUID.randomUUID();
        var revoked=UUID.randomUUID();
        var retired=UUID.randomUUID();
        var canonical=UUID.randomUUID();
        var candidate=UUID.randomUUID();
        var saved=UUID.randomUUID();
        var unsaved=UUID.randomUUID();
        var oldRead=UUID.randomUUID();
        String quote="装订使用麻线。",hidden="草案标记为试用。",body=quote+hidden;
        jdbc.execute("CREATE SCHEMA "+schema);
        try {
            flyway.target("42").load().migrate();
            legacy.update("INSERT INTO conversation(id,owner_id,entry,title) VALUES(?,?,'CHAT','V42 import')",conversation,owner);
            legacy.update("""
                INSERT INTO conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,state)
                VALUES(?,?,'CHAT',1,'fixture','upgrade','{}','COMPLETED')
                """,turn,conversation);
            legacy.update("""
                INSERT INTO conversation_message(id,conversation_id,turn_id,sequence,role,client_message_id,text,model_step)
                VALUES(?,?,?,1,'user',gen_random_uuid(),?,1),(?,?,?,2,'user',gen_random_uuid(),'已撤回原文。',1)
                """,source,conversation,turn,body,revoked,conversation,turn);
            legacy.update("INSERT INTO memory_item(id,owner_id,current_revision) VALUES(?,?,0),(?,?,1),(?,?,0)",
                    retired,owner,canonical,owner,candidate,owner);
            for (UUID id:List.of(retired,canonical,candidate)) {
                legacy.update("""
                    INSERT INTO memory_revision(item_id,revision,base_revision,state,statement,valid_from)
                    VALUES(?,1,0,?,?, '2020-01-01')
                    """,id,id.equals(candidate)?"PENDING":"PUBLISHED",quote);
                legacy.update("""
                    INSERT INTO memory_evidence(item_id,revision,source_id,source_version,quote)
                    VALUES(?,1,?,md5(?),?)
                    """,id,source,body,quote);
            }
            var matter=UUID.randomUUID();
            var feed=UUID.randomUUID();
            var actor=UUID.randomUUID();
            var namesake=UUID.randomUUID();
            var speaker=UUID.randomUUID();
            var differentSpeaker=UUID.randomUUID();
            legacy.update("""
                INSERT INTO memory_social_feed(id,owner_id,application,account_key,channel_key,matter_id,matter_label,model_turn)
                VALUES(?,?,'fixture','account','group',?,'assembly',?)
                """,feed,owner,matter,turn);
            legacy.update("""
                INSERT INTO memory_social_actor(id,owner_id,application,account_key,speaker_key,source_name)
                VALUES(?,?,'fixture','account','first','同名'),(?,?,'fixture','account','second','同名')
                """,actor,owner,namesake,owner);
            legacy.update("""
                INSERT INTO memory_social_event(id,feed_id,external_message,actor_id,occurred_at,body)
                VALUES(?,?,'one',?,now(),?),(?,?,'two',?,now(),?)
                """,speaker,feed,actor,quote,differentSpeaker,feed,namesake,quote);
            legacy.update("INSERT INTO memory_social_item VALUES(?,?,?)",candidate,owner,matter);
            legacy.update("INSERT INTO memory_social_basis VALUES(?,1,?,'direct')",candidate,speaker);
            legacy.update("INSERT INTO memory_social_participant VALUES(?,1,0,'装订','同名',?,0)",candidate,actor);
            var roles=legacy.queryForObject("SELECT memory_social_roles(?,1)::text",String.class,candidate);
            assertTrue(legacy.queryForObject("SELECT memory_social_actor_can_update(?,?,1)",Boolean.class,speaker,candidate));
            assertFalse(legacy.queryForObject("SELECT memory_social_actor_can_update(?,?,1)",Boolean.class,differentSpeaker,candidate));
            legacy.update("INSERT INTO memory_applicability VALUES(?,1,'2020-01-01',null)",canonical);
            legacy.update("INSERT INTO memory_merge VALUES(?,?,1,?,1)",owner,retired,canonical);
            legacy.update("INSERT INTO memory_forget_scope(owner_id,source_id,source_version,quote) VALUES(?,?,md5(?),?)",
                    owner,source,body,hidden);
            legacy.update("INSERT INTO memory_revoked_source(owner_id,source_id,operation_id) VALUES(?,?,?)",owner,revoked,UUID.randomUUID());
            legacy.update("""
                INSERT INTO memory_dream_job(turn_id,owner_id,import_id,import_source,completed_at,failed_at,
                                             retry_count,last_retry_reason,prepared_review)
                VALUES(?,?,?,?,now(),now(),3,'EXTRACTION_STREAM_TIMEOUT','{"document":{"proposals":[]}}')
                """,turn,owner,importId,source);
            legacy.update("INSERT INTO memory_organization_job(item_id,revision,turn_id,owner_id,attempts,finished_at) VALUES(?,1,?,?,2,now())",
                    retired,turn,owner);
            legacy.update("""
                INSERT INTO memory_import_range(turn_id,start_offset,end_offset,source_version,state)
                VALUES(?,0,?,md5(?),'DONE'),(?,?,?,md5(?),'FAILED')
                """,turn,quote.length(),body,turn,quote.length(),body.length(),body);
            legacy.update("INSERT INTO memory_receipt VALUES(?,?,'old-fingerprint','{\"status\":\"SUCCEEDED\"}')",owner,saved);
            legacy.update("""
                INSERT INTO memory_publication_result VALUES(?,?,?,'PUBLISHED',null,?,1),(?,?,?,'UNSAVED','BAD_QUOTE',null,null)
                """,turn,saved,source,retired,turn,unsaved,source);
            legacy.update("INSERT INTO conversation_model_call(turn_id,sequence,purpose,input_cutoff,message_ids) VALUES(?,1,'INITIAL',1,'[]')",turn);
            legacy.update("""
                INSERT INTO conversation_tool_call(turn_id,step,batch_index,call_id,tool,access_version,argument_hash,operation_id,state,receipt,memory_version)
                VALUES(?,1,0,'historical','memory_search',1,'test',?,'SUCCEEDED',jsonb_build_object('pendingReview',jsonb_build_array(
                    jsonb_build_object('itemId',?::uuid,'revision',1,'state','PENDING','sourceId',?::uuid,'quote',?::text))),0)
                """,turn,oldRead,candidate,source,quote);
            assertTrue(legacy.queryForObject("SELECT conversation_memory_operation_current(?)",Boolean.class,oldRead));
            var before=legacy.queryForList("SELECT source_id,ordinal,quote FROM memory_search_fragment WHERE owner_id=? ORDER BY source_id,ordinal",owner);

            Flyway.configure().dataSource(scoped).defaultSchema(schema).load().migrate();
            assertEquals(0,legacy.queryForObject("SELECT count(*) FROM memory_identity_evidence",Integer.class));
            assertEquals(List.of("memory_entity","memory_entity_ref"),legacy.queryForList("""
                SELECT tablename FROM pg_tables WHERE schemaname=current_schema() AND tablename LIKE 'memory_entity%' ORDER BY tablename
                """,String.class));
            assertEquals(25,legacy.queryForObject("""
                SELECT count(*) FROM pg_tables WHERE schemaname=current_schema() AND left(tablename,7)='memory_'
                  AND tablename NOT IN ('memory_entity','memory_entity_ref')
                """,Integer.class));
            assertEquals(before,legacy.queryForList("SELECT source_id,ordinal,quote FROM memory_search_fragment WHERE owner_id=? ORDER BY source_id,ordinal",owner));
            assertTrue(legacy.queryForObject("SELECT conversation_memory_operation_current(?)",Boolean.class,oldRead));
            assertEquals(matter,legacy.queryForObject("SELECT matter_id FROM memory_item WHERE id=?",UUID.class,candidate));
            assertEquals(roles,legacy.queryForObject("SELECT memory_social_roles(?,1)::text",String.class,candidate));
            assertTrue(legacy.queryForObject("SELECT memory_social_actor_can_update(?,?,1)",Boolean.class,speaker,candidate));
            assertFalse(legacy.queryForObject("SELECT memory_social_actor_can_update(?,?,1)",Boolean.class,differentSpeaker,candidate));
            assertEquals("PENDING",legacy.queryForObject("SELECT state FROM memory_revision WHERE item_id=?",String.class,candidate));
            assertEquals("old-fingerprint",legacy.queryForObject("SELECT fingerprint FROM memory_operation WHERE operation_id=?",String.class,saved));
            assertEquals("BAD_QUOTE",legacy.queryForObject("SELECT reason FROM memory_operation WHERE operation_id=?",String.class,unsaved));
            assertEquals(2,legacy.queryForObject("SELECT attempt FROM memory_job WHERE kind='ORGANIZE' AND item_id=?",Integer.class,retired));
            assertEquals("[]",legacy.queryForObject("""
                SELECT (prepared_analysis#>'{document,proposals}')::text FROM memory_job WHERE kind='ANALYZE' AND turn_id=?
                """,String.class,turn));
            try (var migrated = mapperContext(scoped)) {
                var tasks = new DreamingJobs(migrated.getBean(DreamingJobsMapper.class), json, true);
                var receipt=tasks.receipt(owner,importId);
                assertEquals("FAILED",receipt.path("status").asString());
                assertEquals(3,receipt.path("retries").asInt());
                assertEquals(1,receipt.path("merged").asInt());
                assertEquals(1,receipt.path("unsaved").asInt());
                assertEquals(canonical.toString(),receipt.at("/entries/0/itemId").asString());
                var resumed=tasks.resumeImport(owner,importId);
                assertEquals("PROCESSING",resumed.path("status").asString());
                assertEquals(1,resumed.path("reviewedRanges").asInt());
                assertEquals(1,resumed.path("remainingRanges").asInt());
                assertEquals("STOPPED",tasks.stopImport(owner,importId).path("status").asString());
                assertEquals("STOPPED",tasks.resumeImport(owner,importId).path("status").asString());
                assertEquals("NOT_AVAILABLE",tasks.receipt(owner+"-other",importId).path("status").asString());
                legacy.update("UPDATE memory_item SET forgotten=true WHERE id=?",canonical);
                assertEquals(1,tasks.receipt(owner,importId).path("unavailable").asInt());
            }
        } finally {
            jdbc.execute("DROP SCHEMA "+schema+" CASCADE");
        }
    }

    @Test void legacyReviewHonorsAPreviouslyForgottenUncitedPassage() {
        var data=(DriverManagerDataSource)context.getBean(DataSource.class);
        String schema="mem_upgrade_"+UUID.randomUUID().toString().replace("-","");
        var scoped=new DriverManagerDataSource(data.getUrl()+"?currentSchema="+schema,data.getUsername(),data.getPassword());
        var legacy=new JdbcTemplate(scoped);
        UUID source=UUID.randomUUID(),item=UUID.randomUUID(),sibling=UUID.randomUUID();
        String primary="样件已经移交。", hidden="收件人在七楼。", keep="附页独立编号。";
        String body=primary+hidden+keep;
        jdbc.execute("CREATE SCHEMA "+schema);
        try {
            Flyway.configure().dataSource(scoped).defaultSchema(schema).target("34").load().migrate();
            legacy.update("INSERT INTO conversation(id,owner_id,entry,title) VALUES(?,?,'CHAT','historical review')",conversation,owner);
            legacy.update("INSERT INTO conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,state) VALUES(?,?,'CHAT',1,'fixture','legacy','{}','COMPLETED')",turn,conversation);
            legacy.update("INSERT INTO conversation_message(id,conversation_id,turn_id,sequence,role,client_message_id,text,model_step) VALUES(?,?,?,1,'user',gen_random_uuid(),?,1)",source,conversation,turn,body);
            legacy.update("INSERT INTO memory_dream_job(turn_id,owner_id,completed_at,proposal_count) VALUES(?,?,now(),2)",turn,owner);
            for (UUID id:List.of(item,sibling)) {
                legacy.update("INSERT INTO memory_item(id,owner_id,current_revision) VALUES(?,?,1)",id,owner);
                legacy.update("INSERT INTO memory_revision(item_id,revision,base_revision,state,statement,valid_from) VALUES(?,1,0,'PUBLISHED',?,now())",id,id.equals(item)?"移交的样件送至七楼。":keep);
                legacy.update("INSERT INTO memory_evidence(item_id,revision,source_id,source_version,quote) VALUES(?,1,?,md5(?),?)",id,source,body,id.equals(item)?primary:keep);
            }
            legacy.update("INSERT INTO memory_forget_scope(owner_id,source_id,source_version,quote) VALUES(?,?,md5(?),?)",owner,source,body,hidden);
            assertEquals(2,legacy.queryForObject("SELECT count(*) FROM memory_supported_revision",Integer.class));
            Flyway.configure().dataSource(scoped).defaultSchema(schema).load().migrate();
            assertEquals(List.of(sibling),legacy.queryForList("SELECT item_id FROM memory_supported_revision",UUID.class));
            assertEquals(0,legacy.queryForObject("SELECT count(*) FROM memory_context_passage WHERE cited",Integer.class));
        } finally {
            jdbc.execute("DROP SCHEMA "+schema+" CASCADE");
        }
    }

    @Test void compareTransactionTimingsAndObserveContendedOwnerLock() throws Exception {
        var timings=new java.util.LinkedHashMap<String,List<Long>>();
        for (int n=0;n<20;n++) {
            var fact="出发地"+n;
            var origin=say(fact);
            var save=source(origin,fact).put("statement",fact);
            long start=System.nanoTime();
            UUID item=saved(run("save",save));
            recordTime(timings,"save",start);
            var revised="改为车站"+n;
            var correction=say(revised);
            var change=source(correction,revised).put("statement",revised).put("itemId",item.toString()).put("expectedRevision",1);
            start=System.nanoTime();
            saved(run("revise",change));
            recordTime(timings,"revise",start);
            start=System.nanoTime();
            assertEquals(1,run("get",item(item)).path("revisions").size());
            recordTime(timings,"get",start);
            start=System.nanoTime();
            assertEquals("SUCCEEDED",run("revoke_source",source(correction,revised)).path("status").asString());
            recordTime(timings,"revoke_source",start);
        }
        reportTimes(timings);
        var pid=new java.util.concurrent.CompletableFuture<Integer>();
        var origin=say("等候测试");
        var save=source(origin,"等候测试").put("statement","等候测试");
        try (var pool=Executors.newSingleThreadExecutor()) {
            var waiter=transaction.execute(holder->{
                service.lockVersion(owner);
                var future=pool.submit(()->transaction.execute(tx->{
                    pid.complete(jdbc.queryForObject("SELECT pg_backend_pid()",Integer.class));
                    return run("save",save);
                }));
                long start=System.nanoTime();
                long deadline=start+java.util.concurrent.TimeUnit.SECONDS.toNanos(4);
                while(System.nanoTime()<deadline) {
                    if(jdbc.queryForObject("SELECT cardinality(pg_blocking_pids(?))>0",Boolean.class,pid.join())) {
                        System.out.printf("MEMORY_OWNER_LOCK observed_wait_us=%d%n",(System.nanoTime()-start)/1000);
                        return future;
                    }
                    Thread.onSpinWait();
                }
                throw new AssertionError("Did not observe the blocked memory writer");
            });
            saved(waiter.get());
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_SCALE_TEST",matches="1")
    void mixedReadsAndWritesInOneWorkspace() throws Exception {
        String anchor="常用的收件地";
        UUID id=saved(run("save",source(say(anchor),anchor).put("statement",anchor)));
        var barrier=new CyclicBarrier(2);
        var writes=new java.util.LinkedHashMap<String,List<Long>>();
        var reads=new java.util.LinkedHashMap<String,List<Long>>();
        try (var pool=Executors.newSingleThreadExecutor()) {
            var reader=pool.submit(()->{
                for (int n=0;n<20;n++) {
                    barrier.await(10,java.util.concurrent.TimeUnit.SECONDS);
                    long start=System.nanoTime();
                    assertEquals(anchor,run("get",item(id)).at("/revisions/0/statement").asString());
                    recordTime(reads,"mixed_get",start);
                }
                return null;
            });
            for (int n=0;n<20;n++) {
                String text="新增的收件点 "+n;
                var args=source(say(text),text).put("statement",text);
                barrier.await(10,java.util.concurrent.TimeUnit.SECONDS);
                long start=System.nanoTime();
                saved(run("save",args));
                recordTime(writes,"mixed_save",start);
            }
            reader.get();
        }
        reportTimes(reads);
        reportTimes(writes);
    }

    private static void reportTimes(java.util.Map<String,List<Long>> timings) {
        timings.forEach((name,samples)->{
            samples.sort(Long::compareTo);
            System.out.printf("MEMORY_TX %s n=%d median_us=%d p95_us=%d%n",name,samples.size(),samples.get(9),samples.get(18));
        });
    }

    private static void recordTime(java.util.Map<String,List<Long>> timings,String name,long start) {
        timings.computeIfAbsent(name,ignored->new ArrayList<>()).add((System.nanoTime()-start)/1000);
    }

    @Test void purposeAndExpiryConstrainDisclosureEvenForTheSameReaderAndDate() {
        var audience=UUID.randomUUID();
        jdbc.update("INSERT INTO memory_audience(id,owner_id,label) VALUES(?,?,?)",audience,owner,"press editor");
        String content="下周排在周三";
        var fact=source(say(content),content).put("statement",content);
        fact.putObject("fields").put("time","周三");
        UUID id=saved(run("save",fact));
        String instruction="只允许这个编辑拟稿时使用时段，截止到明年";
        var grantArgs=source(say(instruction),instruction).put("itemId",id.toString()).put("expectedRevision",1)
                .put("audienceId",audience.toString()).put("field","time").put("continuous",true)
                .put("expiresAt",java.time.OffsetDateTime.now().plusYears(1).toString());
        assertEquals("NOT_AVAILABLE",run("grant",grantArgs.put("purpose","group_reply")).path("status").asString());
        UUID operation=UUID.randomUUID();
        var granted=run(operation,"grant",grantArgs.put("purpose","draft"));
        assertEquals("SUCCEEDED",granted.path("status").asString());
        assertEquals(List.of("周三"),service.disclosed(owner,audience,List.of(id),LocalDate.now()));
        assertTrue(service.groupFields(owner,audience,"",id).isEmpty());
        jdbc.update("UPDATE memory_grant SET expires_at=now()-interval '1 second' WHERE id=?",UUID.fromString(granted.path("grantId").asString()));
        assertTrue(service.disclosed(owner,audience,List.of(id),LocalDate.now()).isEmpty());
        assertTrue(run("list_grants",item(id)).path("grants").isEmpty());
        assertEquals("NOT_AVAILABLE",run(operation,"grant",grantArgs).path("status").asString());
    }

    @Test void oneMessageSupportsRoutineAndTemporaryException() {
        String routine="松果工坊常在周四开放。";
        String exception="松果工坊本周四暂停。";
        UUID message=say(routine+exception);
        UUID regular=saved(run("save",source(message,routine).put("statement",routine).put("validFrom","2026-01-01")));
        UUID pause=saved(run("save",source(message,exception).put("statement",exception)
                .put("validFrom","2026-12-07").put("validUntil","2026-12-14")));
        for (String date:List.of("2026-12-10","2026-12-17")) {
            var query=json.createObjectNode().put("query","松果工坊").put("kind","revisions");
            query.putObject("targetPeriod").put("from",date);
            var matching=new java.util.HashSet<String>();
            for (var record:run("search",query).path("revisions")) {
                matching.add(record.path("itemId").asString());
                assertEquals(message.toString(),record.path("sourceId").asString());
            }
            assertEquals(date.equals("2026-12-10") ? java.util.Set.of(regular.toString(),pause.toString())
                    : java.util.Set.of(regular.toString()),matching);
        }
    }

    @Test void datedChangeOnlyReplacesItsEffectiveIntervalAndHistoryHasAnOccurrenceDate() {
        UUID original=say("Thursday is my usual time");
        UUID item=saved(run("save",source(original,"Thursday is my usual time").put("statement","Thursday")
                .put("validFrom","2025-01-01")));
        UUID future=say("Friday just for June");
        saved(run("revise",source(future,"Friday just for June").put("statement","Friday")
                .put("itemId",item.toString()).put("expectedRevision",1).put("validFrom","2027-06-01").put("validUntil","2027-07-01")));
        var unspecified=item(item).putNull("targetPeriod");
        var choices=run("get",unspecified);
        assertTrue(choices.path("revisions").isEmpty());
        assertTrue(choices.path("dateChoices").get(0).path("periods").size()>=2);
        assertFalse(choices.toString().contains("Thursday"));
        var current=item(item);
        current.putObject("targetPeriod").putNull("from").putNull("until");
        assertEquals(1,run("get",current).path("revisions").size());
        for (String date:List.of("2027-05-31","2027-06-01","2027-07-01")) {
            var get=item(item);
            get.putObject("targetPeriod").put("from",date);
            var rows=run("get",get).path("revisions");
            assertEquals(1,rows.size(),date);
            assertEquals(date.equals("2027-06-01") ? "Friday" : "Thursday",rows.get(0).path("statement").asString());
        }
        // Revision 1 applies before and after June. Each matching interval must appear exactly once.
        String vector="["+"1,".repeat(383)+"1]";
        jdbc.update("INSERT INTO memory_embedding VALUES(?,?,1,CAST(? AS public.vector))",owner,item,vector);
        var mapper=context.getBean(MemoryMapper.class);
        var may=java.time.OffsetDateTime.parse("2027-05-01T00:00:00+08:00");
        assertEquals(1,mapper.semantic(owner,vector,may,may.plusMonths(1),null,null).size());
        assertTrue(mapper.semantic(owner,vector,may.plusMonths(1),may.plusMonths(2),null,null).isEmpty());
        var spans=mapper.semantic(owner,vector,may,may.plusMonths(3),null,null);
        assertEquals(2,spans.size());
        assertNotEquals(spans.getFirst().receipt(),spans.getLast().receipt());
        var query=json.createObjectNode().put("query","Thursday").put("kind","history");
        query.putObject("targetPeriod").put("from","2001-01-01").put("until","2002-01-01");
        assertTrue(run("search",query).path("history").isEmpty());
        assertEquals("NOT_AVAILABLE",transaction.execute(tx->service.execute(owner+"-other",conversation,turn,
                UUID.randomUUID(),"memory_get",item(item))).path("status").asString());
    }

    @Test void temporalReceiptLosesItsCorrectionWhenOnlyTheCorrectionEvidenceIsRevoked() {
        var original=say("The reception opens at four.");
        var item=saved(run("save",source(original,"opens at four").put("statement","Reception at four")
                .put("validFrom","2001-01-01")));
        var correction=say("The reception now opens at five.");
        saved(run("revise",source(correction,"opens at five").put("statement","Reception at five")
                .put("itemId",item.toString()).put("expectedRevision",1).put("validFrom","2002-01-01")));
        var get=source(original,"opens at four");
        get.putObject("targetPeriod").putNull("from").putNull("until");
        var receipt=run("get",get);
        assertEquals(correction.toString(),receipt.at("/history/0/laterApplicableRevisions/0/sourceId").asString());
        var choices=run("get",item(item).putNull("targetPeriod"));
        assertTrue(choices.path("dateChoices").isArray());
        jdbc.update("INSERT INTO conversation_model_call(turn_id,sequence,purpose,input_cutoff,message_ids) VALUES(?,1,'INITIAL',1,'[]')",turn);
        var operations=new ArrayList<UUID>();
        for (var evidence:List.of(receipt,choices)) {
            var op=UUID.randomUUID();
            jdbc.update("""
                INSERT INTO conversation_tool_call(turn_id,step,batch_index,call_id,tool,access_version,argument_hash,operation_id,state,receipt,memory_version)
                VALUES(?,1,?,?,'memory_get',1,'test',?,'SUCCEEDED',CAST(? AS jsonb),?)
                """,turn,operations.size(),op.toString(),op,evidence.toString(),service.version(owner));
            assertTrue(jdbc.queryForObject("SELECT conversation_memory_operation_current(?)",Boolean.class,op));
            operations.add(op);
        }
        String stale="SELECT count(*) FROM memory_stale_operations(ARRAY[?::uuid,?::uuid])";
        assertEquals(0,jdbc.queryForObject(stale,Integer.class,operations.getFirst(),operations.getLast()));
        assertEquals("SUCCEEDED",run("revoke_source",source(correction,"opens at five")).path("status").asString());
        assertEquals(2,jdbc.queryForObject(stale,Integer.class,operations.getFirst(),operations.getLast()));
        for (var op:operations)
            assertFalse(jdbc.queryForObject("SELECT conversation_memory_operation_current(?)",Boolean.class,op));
        var after=run("get",get);
        assertTrue(after.at("/history/0/quote").asString().contains("opens at four"));
        assertTrue(after.at("/history/0/laterApplicableRevisions").isEmpty());
    }

    @Test void correctionRetiresIndirectInferencesButKeepsIndependentEvidence() {
        String fact="The editor selects the venue.", hypothesis="Ask the editor to decide.",
                derived="Reserve only after the editor chooses.", independent="The editor must sign the form.";
        var items = new ArrayList<UUID>();
        for (String text:List.of(fact,hypothesis,derived,independent))
            items.add(saved(run("save",source(say(text),text).put("statement",text))));
        var mapper=context.getBean(MemoryMapper.class);
        for(int n=1;n<=2;n++) mapper.recordRevisionOrigins(owner,items.get(n),1,
                json.writeValueAsString(List.of(java.util.Map.of("itemId",items.get(n-1),"revision",1))));
        jdbc.update("INSERT INTO memory_social_context_dependency(item_id,revision,context_item,context_revision) VALUES(?,1,?,1)",
                items.getLast(),items.getFirst());
        String count="SELECT count(*) FROM memory_supported_revision WHERE owner_id=? AND current_revision=revision";
        assertEquals(4,jdbc.queryForObject(count,Integer.class,owner));
        String correction="The editor signs for compliance only.";
        saved(run("revise",source(say(correction),correction).put("statement",correction)
                .put("expectedRevision",1).put("itemId",items.getFirst().toString())));
        assertEquals(2,jdbc.queryForObject(count,Integer.class,owner));
        var jobs=context.getBean(com.linkmind.memory.dreaming.DreamingJobsMapper.class);
        var affected=jobs.affected(owner,turn);
        assertEquals(java.util.Set.of(hypothesis,derived),affected.stream().map(row->row.get("statement"))
                .collect(java.util.stream.Collectors.toSet()));
        assertTrue(jobs.affected(owner+"-other",turn).isEmpty());
        assertEquals("SUCCEEDED",run("forget",item(items.get(1))).path("status").asString());
        assertTrue(jobs.affected(owner,turn).isEmpty());
    }

    @Test void collaborativeHistoryKeepsAnotherSourceAlongsideALongWitnessReport() {
        var feed=UUID.randomUUID();
        jdbc.update("""
                INSERT INTO memory_social_feed(id,owner_id,application,account_key,channel_key,matter_id,matter_label,model_turn)
                VALUES(?,?,'notes','fixture','band',?,'reed stage',?)
                """,feed,owner,UUID.randomUUID(),turn);
        var sources=new ArrayList<UUID>();
        for (String note:List.of("Installed optical isolation.Three songs without hum.", "hum on input.".repeat(12))) {
            var actor=UUID.randomUUID();
            var event=UUID.randomUUID();
            jdbc.update("INSERT INTO memory_social_actor(id,owner_id,application,account_key,speaker_key,source_name) VALUES(?,?,'notes','fixture',?,?)",
                    actor,owner,actor.toString(),actor.toString());
            jdbc.update("INSERT INTO memory_social_event(id,feed_id,external_message,actor_id,occurred_at,body) VALUES(?,?,?,?,now(),?)",
                    event,feed,event.toString(),actor,note);
            sources.add(event);
        }
        var found=run("search",json.createObjectNode().put("query","hum").put("kind","history").put("subject","everyone"));
        var visible=new java.util.HashSet<String>();
        found.path("history").forEach(r->visible.add(r.path("sourceId").asString()));
        assertTrue(sources.stream().allMatch(id->visible.contains(id.toString())),found.toString());
        var selective=run("search",json.createObjectNode().put("query","three songs").put("kind","history").put("subject","everyone"));
        assertTrue(selective.path("history").toString().contains("Installed optical isolation"),selective.toString());
        assertEquals("SUCCEEDED",run("forget",source(sources.getFirst(),"Installed optical isolation.")).path("status").asString());
        var after=run("search",json.createObjectNode().put("query","three songs").put("kind","history").put("subject","everyone"));
        assertTrue(after.path("history").toString().contains("Three songs without hum"));
        assertFalse(after.toString().contains("Installed optical isolation"));
    }

    @Test void linkedDirectoryIdentitiesAreIndependentOfMessagesAndReceiptsExpire() {
        UUID person=UUID.randomUUID(), other=UUID.randomUUID();
        for (String platform:List.of("alpha","beta")) {
            jdbc.update("""
                INSERT INTO channel_connection(owner_id,account_id,own_username,enabled,version,cursor,provider,model,application,label,selected)
                VALUES(?,'local','local',true,1,0,'fixture','test',?,'fixture',true)
                """,owner,platform);
            for (var id:List.of(person,other))
                jdbc.update("""
                    INSERT INTO memory_social_actor(id,owner_id,application,account_key,speaker_key,source_name,person_id,person_name)
                    VALUES(gen_random_uuid(),?,?,'local',?,? ,?,'Shared display name')
                    """,owner,platform,platform+id,"name-"+platform+id,id);
        }
        var list=run("list",json.createObjectNode().put("entityId",person.toString()));
        assertEquals(2,list.path("profiles").path(0).path("accounts").size());
        for (var account:list.at("/profiles/0/accounts")) {
            assertFalse(account.has("idType"));
            assertFalse(account.has("publicHandle"));
        }
        assertFalse(list.has("platforms")); // the test channels have not registered an identifier type
        var previous=list.deepCopy();
        ((ObjectNode)previous.at("/profiles/0/accounts/0")).put("idType","UID").putNull("publicHandle");
        assertFalse(jdbc.queryForObject("SELECT memory_identity_receipt_current(?,?::jsonb)",Boolean.class,owner,previous.toString()));
        assertTrue(list.path("revisions").isEmpty());
        assertFalse(list.toString().contains(other.toString()));
        assertEquals(2,service.settings(owner,"identities",null,null,"").path("profiles").size());
        assertTrue(service.settings(owner+"-other","identities",null,null,"").path("profiles").isEmpty());
        assertEquals(1,service.settings(owner,"catalog",null,null,"alpha"+person).path("profiles").size());
        assertFalse(service.settings(owner,"notes",null,null,"").has("profiles"));
        var query=json.createObjectNode().put("query","Shared display name");
        assertEquals(2,run("search",query).path("profiles").size());
        for (String term:List.of("alpha"+person,"beta"+person,"name-alpha"+person)) {
            var receipt=run("search",query.put("query",term));
            assertEquals(1,receipt.path("profiles").size());
            assertTrue(receipt.toString().contains("beta"+person));
            assertTrue(receipt.toString().contains("alpha"+person));
        }
        query.putObject("targetPeriod").put("from","2002-01-01");
        assertFalse(run("search",query).has("profiles"));
        UUID op=UUID.randomUUID();
        jdbc.update("INSERT INTO conversation_model_call(turn_id,sequence,purpose,input_cutoff,message_ids) VALUES(?,1,'INITIAL',1,'[]')",turn);
        jdbc.update("""
            INSERT INTO conversation_tool_call(turn_id,step,batch_index,call_id,tool,access_version,argument_hash,operation_id,state,receipt,memory_version)
            VALUES(?,1,0,'identity','memory_list',1,'test',?,'SUCCEEDED',CAST(? AS jsonb),0)
            """,turn,op,list.toString());
        jdbc.update("UPDATE memory_social_actor SET person_id=null,person_name=null WHERE person_id=?",other);
        assertTrue(jdbc.queryForObject("SELECT conversation_memory_operation_current(?)",Boolean.class,op));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM memory_stale_operations(ARRAY[?]::uuid[])",Integer.class,op));
        var actor=jdbc.queryForObject("SELECT id FROM memory_social_actor WHERE person_id=? AND application='alpha'",UUID.class,person);
        var ref=json.createObjectNode();
        var fact=ref.putArray("history").addObject().putObject("collaboration");
        fact.put("personId",person.toString()).put("actorId",actor.toString()).put("confirmedName","Shared display name");
        UUID valid=UUID.randomUUID(),wrong=UUID.randomUUID();
        for (var id:List.of(valid,wrong)) {
            if (id.equals(wrong)) fact.putArray("aliases").add("stale alias");
            jdbc.update("""
                INSERT INTO conversation_tool_call(turn_id,step,batch_index,call_id,tool,access_version,argument_hash,operation_id,state,receipt,memory_version)
                VALUES(?,1,?,?,'memory_search',1,'test',?,'SUCCEEDED',CAST(? AS jsonb),0)
                """,turn,id.equals(valid)?1:2,id.toString(),id,ref.toString());
        }
        assertEquals(List.of(wrong),jdbc.queryForList("SELECT id FROM memory_stale_identities(ARRAY[?,?,?]::uuid[])",UUID.class,op,valid,wrong));
        jdbc.update("UPDATE memory_social_actor SET person_name='Changed' WHERE person_id=?",person);
        assertEquals(2,jdbc.queryForObject("SELECT count(*) FROM memory_stale_identities(ARRAY[?,?]::uuid[])",Integer.class,valid,wrong));
        jdbc.update("UPDATE memory_social_actor SET person_name='Shared display name' WHERE person_id=?",person);
        jdbc.update("UPDATE channel_connection SET enabled=false WHERE owner_id=? AND application='beta'",owner);
        assertFalse(jdbc.queryForObject("SELECT conversation_memory_operation_current(?)",Boolean.class,op));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM memory_stale_operations(ARRAY[?]::uuid[])",Integer.class,op));
        assertFalse(run("list",json.createObjectNode().put("entityId",person.toString())).toString().contains("beta"+person));
    }

    @Test void vectorSearchKeepsLookingAfterTheClosestEvidenceHasDisappeared() {
        String text="The studio has a ramp";
        var item=saved(run("save",source(say(text),text).put("statement",text)));
        String vector="[1,"+"0,".repeat(382)+"0]";
        String far="[0,1,"+"0,".repeat(381)+"0]";
        jdbc.update("INSERT INTO memory_embedding VALUES(?,?,1,?::public.vector)",owner,item,far);
        // The nearest 64 published candidates have no readable evidence.
        jdbc.update("""
            WITH added AS (
                INSERT INTO memory_item(id,owner_id,current_revision)
                SELECT gen_random_uuid(),?,1 FROM generate_series(1,64) RETURNING id
            ), revisions AS (
                INSERT INTO memory_revision(item_id,revision,base_revision,state,statement,fields,valid_from)
                SELECT id,1,0,'PUBLISHED','not accessible','{}',now() FROM added
            ), windows AS (
                INSERT INTO memory_applicability(item_id,revision,starts) SELECT id,1,now() FROM added
            )
            INSERT INTO memory_embedding SELECT ?,id,1,?::public.vector FROM added
            """,owner,owner,vector);
        var now=java.time.OffsetDateTime.now();
        var hits=context.getBean(MemoryMapper.class).semantic(owner,vector,now,now.plusSeconds(1),null,null);
        assertEquals(1,hits.size());
        assertEquals(item.toString(),json.readTree(hits.getFirst().receipt()).get("itemId").asString());
        var expected=new ArrayList<String>();
        for (int n=1;n<=16;n++) {
            String fact="Studio "+n;
            var id=saved(run("save",source(say(fact),fact).put("statement",fact)));
            expected.add(id.toString());
            jdbc.update("INSERT INTO memory_embedding VALUES(?,?,1,?::public.vector)",owner,id,"[1,"+n+","+"0,".repeat(381)+"0]");
        }
        for (int attempt=0;attempt<8;attempt++) {
            var actual=context.getBean(MemoryMapper.class).semantic(owner,vector,now,now.plusSeconds(1),null,null).stream()
                    .map(n->json.readTree(n.receipt()).get("itemId").asString()).toList();
            assertEquals(expected.subList(0,12),actual);
        }
    }

    @Test void relatedExcludesExpiredPremisesWhileExplicitHistoryStillWorks() {
        String text="I used to rent the orange studio";
        var id=saved(run("save",source(say(text),text).put("statement",text)
                .put("validFrom","2000-01-01").put("validUntil","2001-01-01")));
        assertTrue(service.related(owner,text).isEmpty());
        var args=item(id);
        args.putObject("targetPeriod").put("from","2000-07-01");
        assertEquals(1,run("get",args).path("revisions").size());
    }

    @Test void chineseSearchRanksSpecificEvidenceAndCanBeReformulated() {
        String reference="南岸剧场的无障碍入口在北门";
        UUID evidence=say(reference);
        UUID relevant=saved(run("save",source(evidence,reference).put("statement",reference)));
        String distractor="南岸剧场的售票窗口在南门";
        UUID other=say(distractor);
        saved(run("save",source(other,distractor).put("statement",distractor)));

        var paraphrase=json.createObjectNode().put("query","哪里能推轮椅进去");
        var noMatch=run("search",paraphrase);
        assertTrue(noMatch.path("revisions").isEmpty());
        assertTrue(noMatch.path("history").isEmpty());

        var reformulation=json.createObjectNode().put("query","南岸剧场 无障碍入口");
        var found=run("search",reformulation);
        assertEquals(relevant.toString(),found.path("revisions").path(0).path("itemId").asString());
        assertEquals(evidence.toString(),found.path("history").path(0).path("sourceId").asString());
        assertEquals(reference,found.path("history").path(0).path("quote").asString());
    }

    @Test
    @EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_SCALE_TEST",matches="1")
    void measureRevisionRetrievalAtIncreasingOwnerLoads() {
        transaction.executeWithoutResult(tx -> {
            // Leave the normal schema and other owners intact after each benchmark run.
            tx.setRollbackOnly();
            jdbc.execute("SET LOCAL statement_timeout='20s'");
            jdbc.execute("CREATE TEMP TABLE mem_load(n integer, item uuid, src uuid, body text) ON COMMIT DROP");
            UUID target=UUID.randomUUID();
            jdbc.update("INSERT INTO memory_entity VALUES (?,?)",owner,target);
            int previous=0;
            for (int size:List.of(1_000,10_000,100_000)) {
                jdbc.update("""
                    INSERT INTO mem_load SELECT n,gen_random_uuid(),gen_random_uuid(),
                      CASE WHEN n=1 THEN 'saffron catalogue' ELSE 'inventory fixture '||n END FROM generate_series(?,?) n
                    """,previous+1,size);
                jdbc.update("""
                    INSERT INTO conversation_message(id,conversation_id,turn_id,sequence,role,client_message_id,text,model_step)
                    SELECT src,?,?,n,'user',gen_random_uuid(),body,1 FROM mem_load WHERE n>?
                    """,conversation,turn,previous);
                jdbc.update("INSERT INTO memory_item(id,owner_id,current_revision) SELECT item,?,1 FROM mem_load WHERE n>?",owner,previous);
                jdbc.update("""
                    INSERT INTO memory_revision(item_id,revision,base_revision,state,statement,valid_from)
                    SELECT item,1,0,'PUBLISHED',body,'2020-01-01'::timestamptz FROM mem_load WHERE n>?
                    """,previous);
                jdbc.update("INSERT INTO memory_applicability SELECT item,1,'2020-01-01'::timestamptz,null FROM mem_load WHERE n>?",previous);
                jdbc.update("""
                    INSERT INTO memory_evidence(item_id,revision,source_id,source_version,quote)
                    SELECT item,1,src,md5(body),body FROM mem_load WHERE n>?
                    """,previous);
                // One profile with 60 independently supported notes, then unrelated profiles of the same name.
                long writing=System.nanoTime();
                jdbc.update("INSERT INTO memory_entity SELECT ?,item FROM mem_load WHERE n>greatest(60,?)",owner,previous);
                jdbc.update("""
                    INSERT INTO memory_entity_ref
                    SELECT ?,item,1,1,CASE WHEN n<=60 THEN ? ELSE item END,'inventory',ARRAY['project'],'subject','note'
                    FROM mem_load WHERE n>?
                    """,owner,target,previous);
                jdbc.update("""
                    INSERT INTO memory_topic_member(owner_id,item_id,revision,topic,cues,prominence,topic_id)
                    SELECT ?,item,1,body,'',0,item FROM mem_load WHERE n>?
                    """,owner,previous);
                long writeMs=(System.nanoTime()-writing)/1_000_000;
                // Autovacuum cannot see this uncommitted batch. Collect planner statistics in the isolated schema.
                if (System.getenv("LINKMIND_MEMORY_TEST_SCHEMA")!=null)
                    jdbc.execute("ANALYZE memory_topic_member,memory_entity_ref,memory_entity,memory_item,memory_revision,memory_evidence,memory_applicability,conversation_message");
                var reads=new ArrayList<Long>();
                for (int sample=0;sample<4;sample++) {
                    long start=System.nanoTime();
                    var detail=service.overview(owner,null,null,target,0);
                    reads.add((System.nanoTime()-start)/1_000_000);
                    assertEquals(60,detail.path("profiles").get(0).path("size").asInt());
                    assertEquals(12,detail.path("revisions").size());
                    assertEquals(50,detail.path("experiences").size());
                }
                System.out.printf("PROFILE_SCALE items=%d inserted=%d ref_write_ms=%d overview_ms=%s%n",
                        size,size-previous,writeMs,reads);
                long opening=System.nanoTime();
                var index=service.overview(owner,null,null,0);
                System.out.printf("DIRECTORY_SCALE items=%d overview_ms=%d%n",size,(System.nanoTime()-opening)/1_000_000);
                assertEquals(48,index.path("topics").size());
                assertTrue(index.path("profiles").size()<=48);
                var cursor=UUID.fromString(index.path("nextDirectory").asString());
                var next=service.overview(owner,null,null,null,0,cursor,"");
                var seen=new java.util.HashSet<String>();
                for (var batch:List.of(index,next))
                    for (var row:batch.path("topics")) assertTrue(seen.add(row.path("id").asString()));
                var match=service.overview(owner,null,null,null,0,null,"saffron");
                assertEquals(1,match.path("topics").size());
                assertFalse(match.hasNonNull("nextDirectory"));
                previous=size;
                boolean fallback="1".equals(System.getenv("LINKMIND_MEMORY_SCALE_FALLBACK"));
                var query=json.createObjectNode().put("query",fallback ? "crocus" : "saffron").put("kind","revisions");
                if (fallback) query.put("fallbackQuery","saffron");
                var times=new ArrayList<Long>();
                int correct=0;
                for (int trial=0;trial<20;trial++) {
                    long start=System.nanoTime();
                    var results=run("search",query).path("revisions");
                    long elapsed=(System.nanoTime()-start)/1_000_000;
                    times.add(elapsed);
                    if (results.size()==1 && results.get(0).path("statement").asString().equals("saffron catalogue")) correct++;
                }
                times.sort(Long::compareTo);
                System.out.printf("MEMORY_SCALE path=%s items=%d correct=%d/%d median_ms=%d p95_ms=%d%n",
                        fallback ? "fallback" : "direct",size,correct,times.size(),times.get(times.size()/2),times.get(18));
                assertEquals(times.size(),correct);
            }
        });
    }

    @Test void pendingConfirmationCannotOverrideLaterCorrectionAndAudienceGetsOnlyProjectedField() {
        var audience=UUID.randomUUID();
        var today=LocalDate.now(java.time.ZoneId.of("Asia/Singapore"));
        jdbc.update("INSERT INTO memory_audience(id,owner_id,label) VALUES(?,?,?)",audience,owner,"test readers");
        UUID source=say("Thursday for scheduling;private explanation.");
        ObjectNode save=source(source,"Thursday for scheduling").put("statement","Thursday for scheduling");
        save.putObject("fields").put("availability","Thursday");
        UUID item=saved(run("save",save));
        UUID authorization=say("Tell the group my available time going forward");
        JsonNode grant=run("grant",source(authorization,"Tell the group").put("itemId",item.toString()).put("audienceId",audience.toString())
                .put("field","availability").put("expectedRevision",1).put("continuous",true));
        assertEquals("SUCCEEDED",grant.path("status").asString());
        assertEquals(grant.path("grantId"),run("list_grants",item(item)).path("grants").get(0).path("grantId"));
        UUID possible=say("Perhaps Monday");
        UUID tentative=saved(run("save",source(possible,"Perhaps Monday").put("statement","Perhaps Monday")));
        assertEquals("Perhaps Monday",run("get",item(tentative)).path("revisions").get(0).path("statement").asString());
        assertTrue(service.disclosed(owner,audience,List.of(tentative),today).isEmpty());
        UUID definite=say("Friday for scheduling;private reason.");
        ObjectNode update=source(definite,"Friday for scheduling").put("itemId",item.toString()).put("expectedRevision",1)
                .put("statement","Friday for scheduling");
        update.putObject("fields").put("availability","Friday");
        saved(run("revise",update));
        assertEquals(List.of("Friday"),service.disclosed(owner,audience,List.of(item),today));
        run("revoke",source(authorization,"Tell the group").put("grantId",grant.path("grantId").asString()));
        assertTrue(service.disclosed(owner,audience,List.of(item),today).isEmpty());
        assertTrue(run("list_grants",item(item)).path("grants").isEmpty());
    }
    @Test void boundedRelatedRevisionsRespectSourceAndAvailability() {
        String name="我们班叫白桦组。", habit="出门集合牌要署班名。";
        UUID message=say(name+habit+"隔壁教室另有备用钥匙。");
        UUID label=saved(run("save",source(message,name).put("statement",name)));
        UUID anchor=saved(run("save",source(message,habit).put("statement",habit)));
        String older="借用天文馆贴纸";
        UUID unrelated=say(older);
        saved(run("save",source(unrelated,older).put("statement",older)));
        var query=json.createObjectNode().put("query","集合牌").put("kind","revisions");
        var hits=run("search",query).path("revisions");
        assertEquals(2,hits.size());
        assertEquals(anchor.toString(),hits.get(0).path("itemId").asString());
        assertEquals(label.toString(),hits.get(1).path("itemId").asString());
        assertFalse(hits.toString().contains("备用钥匙"));
        assertEquals(1,run("get",item(anchor)).path("revisions").size());
        UUID forget=say("忘掉班级名称");
        assertEquals("SUCCEEDED",run("forget",source(forget,"忘掉班级名称").put("itemId",label.toString())).path("status").asString());
        assertEquals(1,run("search",query).path("revisions").size());
    }

    @Test
    @EnabledIfEnvironmentVariable(named="LINKMIND_RANKING_SCALE_REPORT",matches=".+")
    void compareRankingsAtIncreasingOwnerLoads() throws Exception {
        var report=json.createArrayNode();
        var questions=List.of("缎带架的取件门在哪里", "工坊选棉纸的两条理由", "核对石榴库次日门牌", "染料瓶是谁供货");
        var active=List.of("缎带架取件走朱槿东门", "工坊选棉纸因为吸墨均匀", "工坊选棉纸因为折叠不开裂", "石榴库次日门牌为 D73");
        var gold=List.of(List.of(active.get(0)),List.of(active.get(1),active.get(2)),List.of(active.get(3)),List.<String>of());
        var noise=List.of("缎带架盘点", "绘图室清点棉纸", "仓库核对门牌", "染料瓶装箱", "装订间领料", "维修台备料", "工作室核销票据", "收件站盘库");
        var locations=List.of("红松","白蜡","蓝桉","黄葛","黑桦","青冈","水杉","银杏");
        transaction.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            var allowed=new java.util.LinkedHashMap<String,String>();
            for (String fact:active) allowed.put(saved(run("save",source(say(fact),fact).put("statement",fact))).toString(),fact);
            String old="石榴库旧门牌为 A11";
            saved(run("save",source(say(old),old).put("statement",old).put("validFrom","2000-01-01").put("validUntil","2001-01-01")));
            String privateNote="染料瓶供货由林鸮代办";
            UUID removed=say(privateNote);
            saved(run("save",source(removed,privateNote).put("statement",privateNote)));
            run("revoke_source",source(removed,privateNote));
            jdbc.execute("CREATE TEMP TABLE quality_seed(n integer,item uuid,src uuid,body text) ON COMMIT DROP");
            int previous=0;
            for (int total:List.of(1000,10000,100000)) {
                // Repeated checklists produce many independent source and item IDs even when wording is identical.
                int end=total-active.size()-2;
                jdbc.update("""
                    INSERT INTO quality_seed SELECT n,gen_random_uuid(),gen_random_uuid(),
                       (CAST(? AS text[]))[1+(n%8)] || '分站' || (CAST(? AS text[]))[1+(n/8%8)] || '第' || (1+(n/64%16)) || '轮'
                    FROM generate_series(?,?) n
                    """, "{"+String.join(",",locations)+"}", "{"+String.join(",",noise)+"}",previous+1,end);
                jdbc.update("""
                    INSERT INTO conversation_message(id,conversation_id,turn_id,sequence,role,client_message_id,text,model_step)
                    SELECT src,?,?,100+n,'user',gen_random_uuid(),body,1 FROM quality_seed WHERE n>?
                    """,conversation,turn,previous);
                jdbc.update("INSERT INTO memory_item(id,owner_id,current_revision) SELECT item,?,1 FROM quality_seed WHERE n>?",owner,previous);
                jdbc.update("INSERT INTO memory_revision(item_id,revision,base_revision,state,statement,valid_from) SELECT item,1,0,'PUBLISHED',body,'2020-01-01' FROM quality_seed WHERE n>?",previous);
                jdbc.update("INSERT INTO memory_applicability SELECT item,1,'2020-01-01',null FROM quality_seed WHERE n>?",previous);
                jdbc.update("INSERT INTO memory_evidence(item_id,revision,source_id,source_version,quote) SELECT item,1,src,md5(body),body FROM quality_seed WHERE n>?",previous);
                previous=end;
                var stage=report.addObject().put("total",total);
                stage.set("allowed",json.valueToTree(allowed));
                stage.set("noise",json.valueToTree(jdbc.queryForList("select body,array_to_string(array_agg(item order by item),',') as ids from quality_seed group by body order by body")));
                var rows=stage.putArray("questions");
                for (int j=0;j<questions.size();j++) {
                    var args=json.createObjectNode().put("query",questions.get(j)).put("kind","revisions");
                    long start=System.nanoTime();
                    var hits=run("search",args).path("revisions");
                    var row=rows.addObject().put("query",questions.get(j)).put("searchMs",(System.nanoTime()-start)/1_000_000);
                    row.set("gold",json.valueToTree(gold.get(j)));
                    var found=row.putArray("lexical");
                    var returned=new java.util.HashSet<String>();
                    for (var hit:hits) {
                        String statement=hit.path("statement").asString();
                        assertFalse(List.of(old,privateNote).contains(statement));
                        found.addObject().put("id",hit.path("itemId").asString()).put("body",statement);
                        returned.add(statement);
                    }
                    assertTrue(returned.containsAll(gold.get(j)),row.toString());
                    if (gold.get(j).isEmpty()) assertTrue(returned.isEmpty(),row.toString());
                }
            }
        });
        java.nio.file.Files.writeString(java.nio.file.Path.of(System.getenv("LINKMIND_RANKING_SCALE_REPORT")),report.toString());
    }

    @Test @EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_MODELS",matches=".+")
    void reportHybridRankingOnFrozenChineseQuestions() throws Exception {
        hybridRanking("/memory-chinese-ranking.json");
    }

    @Test @EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_MODELS",matches=".+")
    void reportIndependentChineseSample() throws Exception {
        hybridRanking("/memory-chinese-holdout.json");
    }

    private void hybridRanking(String resource) throws Exception {
        var local=new MemoryService(context.getBean(MemoryMapper.class),json,"Asia/Singapore");
        local.configureModels(System.getenv("LINKMIND_MEMORY_MODELS"));
        int top=0,found=0;
        try (var input=getClass().getResourceAsStream(resource)) {
            var cases=json.readTree(input);
            for (var row:cases) for (String key:List.of("fact","distractor")) {
                String text=row.path(key).asString();
                UUID id=saved(run("save",source(say(text),text).put("statement",text)));
                jdbc.update("""
                    insert into memory_embedding(owner_id,item_id,revision,e5_small_v1)
                    values(?,?,1,?::public.vector)
                    """,owner,id,local.embedStatement(text));
            }
            for (var row:cases) {
                var query=json.createObjectNode().put("query",row.path("query").asString()).put("kind","revisions");
                var answer=transaction.execute(tx->local.execute(owner,conversation,turn,UUID.randomUUID(),"memory_search",query));
                var hits=answer.path("revisions");
                String target=row.path("fact").asString();
                if (target.equals(hits.path(0).path("statement").asString())) top++;
                for (var hit:hits) if (target.equals(hit.path("statement").asString())) {found++; break;}
            }
            System.out.printf("MEMORY_HYBRID top=%d found=%d total=%d resource=%s%n",top,found,cases.size(),resource);
            for (String absent:List.of("染料瓶是谁供货","上次的牙医叫什么名字")) {
                var query=json.createObjectNode().put("query",absent).put("kind","revisions");
                var answer=transaction.execute(tx->local.execute(owner,conversation,turn,UUID.randomUUID(),"memory_search",query));
                assertTrue(answer.path("revisions").isEmpty(),answer.toString());
            }
            assertTrue(found>=cases.size()/2);
        } finally { local.closeInference(); }
    }

    @Test void reportChineseRankingAgainstFrozenSyntheticFacts() throws Exception {
        JsonNode cases;
        try (var input=getClass().getResourceAsStream("/memory-chinese-ranking.json")) {
            cases=json.readTree(input);
        }
        for (var row:cases) {
            for (String key:List.of("fact","distractor")) {
                String text=row.path(key).asString();
                saved(run("save",source(say(text),text).put("statement",text)));
            }
        }
        String rewritesFile=System.getenv("LINKMIND_RANKING_REWRITES");
        JsonNode rewrites=rewritesFile==null ? json.createObjectNode()
                : json.readTree(java.nio.file.Files.readString(java.nio.file.Path.of(rewritesFile)));
        var report=json.createArrayNode();
        for (var row:cases) {
            String query=row.path("query").asString();
            var result=run("search",json.createObjectNode().put("query",query).put("kind","revisions"));
            var entry=report.addObject().put("query",query).put("target",row.path("fact").asString());
            var ranked=entry.putArray("lexical");
            for (var hit:result.path("revisions")) ranked.add(hit.path("statement").asString());
            if (rewrites.has(query)) {
                var rewritten=run("search",json.createObjectNode().put("query",rewrites.path(query).asString()).put("kind","revisions"));
                var alternatives=entry.putArray("rewritten");
                for (var hit:rewritten.path("revisions")) alternatives.add(hit.path("statement").asString());
            }
        }
        var file=System.getenv("LINKMIND_RANKING_REPORT");
        if (file!=null) java.nio.file.Files.writeString(java.nio.file.Path.of(file),report.toString());
        // The exact identifiers are controls for maintaining precision alongside semantic recall.
        for (int i=cases.size()-2;i<cases.size();i++)
            assertEquals(report.get(i).path("target").asString(),report.get(i).path("lexical").get(0).asString());
    }
    @Test void modelSuppliedReformulationRunsWithinTheSameScopeOnlyOnAMiss() {
        String stated="使用无障碍坡道请走北门。";
        UUID id=saved(run("save",source(say(stated),stated).put("statement",stated)));
        say("我应该从哪个入口进去？");
        var query=json.createObjectNode().put("query","哪里推轮椅进去").put("fallbackQuery","无障碍坡道").put("kind","revisions");
        var interrupted=transaction.execute(tx->service.execute(owner,conversation,turn,UUID.randomUUID(),"memory_search",query,() -> false));
        assertTrue(interrupted.path("revisions").isEmpty());
        var fallback=run("search",query);
        assertEquals("reformulation",fallback.path("queryVariant").asString());
        assertEquals(id.toString(),fallback.path("revisions").get(0).path("itemId").asString());
        assertTrue(run("search",query.deepCopy().put("query","北门")).path("queryVariant").isMissingNode());
        var historic=query.deepCopy();
        historic.putObject("targetPeriod").put("from","1990-01-01").put("until","1990-02-01");
        assertTrue(run("search",historic).path("revisions").isEmpty());
        var other=transaction.execute(tx->service.execute(owner+"-other",conversation,turn,UUID.randomUUID(),"memory_search",query));
        assertEquals("NOT_AVAILABLE",other.path("status").asString());
        UUID forget=say("忘记这个入口");
        run("forget",source(forget,"忘记这个入口").put("itemId",id.toString()));
        assertTrue(run("search",query).path("revisions").isEmpty());
    }
    @Test void scopedSubjectSearchAlsoFiltersHistoryAndPreservesUnknownFacts() {
        String their="友人阿简的备份地点是山顶仓。";
        String own="我的备份地点是青松仓。";
        String legacy="备份设备使用灰色电源线。";
        UUID source=say(their+own);
        saved(run("save",source(source,their).put("statement",their).put("subject","other").put("subjectMention","友人阿简")));
        saved(run("save",source(source,own).put("statement",own).put("subject","owner").put("subjectMention","我")));
        saved(run("save",source(say(legacy),legacy).put("statement",legacy)));
        var search=json.createObjectNode().put("query","备份").put("subject","owner");
        var forOwner=run("search",search);
        assertTrue(forOwner.toString().contains("青松仓") && forOwner.toString().contains("灰色电源线"));
        assertFalse(forOwner.toString().contains("山顶仓"));
        var personalDefault=run("search",search.deepCopy().putNull("subject"));
        assertEquals(forOwner.path("revisions"),personalDefault.path("revisions"));
        assertEquals(forOwner.path("history"),personalDefault.path("history"));
        var allSubjects=run("search",search.deepCopy().put("subject","everyone"));
        assertTrue(allSubjects.toString().contains("山顶仓") && allSubjects.toString().contains("青松仓") && allSubjects.toString().contains("灰色电源线"));
        var forOther=run("search",search.deepCopy().put("subject","other"));
        assertTrue(forOther.toString().contains("山顶仓"));
        assertFalse(forOther.toString().contains("青松仓"));
        var general=run("search",json.createObjectNode().put("query","备份"));
        assertTrue(general.toString().contains("山顶仓") && general.toString().contains("青松仓"));
        String ambiguous="备份站新增临时柜。";
        saved(run("save",source(say(ambiguous),ambiguous).put("statement",ambiguous)
                .put("subject","other").put("subjectMention","不在引文里的名字")));
        assertTrue(run("search",search).toString().contains("临时柜"));
    }
    @Test void namedSubjectUsesTheCurrentRequestAndAnAttributedSource() {
        String own="我的取货点是小木屋。", other="我的朋友阿薇的取货点是大石桥。";
        UUID mine=say(own);
        UUID item=saved(run("save",source(mine,own).put("statement",own).put("subject","owner").put("subjectMention","我")));
        saved(run("save",source(say(other),other).put("statement",other).put("subject","other").put("subjectMention","我的朋友阿薇")));
        say("阿薇的取货点在哪里？");
        var query=json.createObjectNode().put("query","取货点").put("subject","owner").put("namedSubject","阿薇");
        var result=run("search",query);
        assertTrue(result.toString().contains("大石桥") && !result.toString().contains("小木屋"));
        assertEquals("INVALID",run("search",query.deepCopy().put("namedSubject","另一位")).path("status").asString());
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,() ->
                jdbc.update("UPDATE memory_evidence SET subject_scope=NULL WHERE item_id=?",item));
    }
    @Test void adjacentFragmentUsesTheExactLiveSourceVersionWithoutKnowingItsWords() {
        String fact="茶柜移到靠窗一侧。";
        UUID id=say("器材已经就位。"+fact+"这里是选定的地方。");
        var hit=run("search",json.createObjectNode().put("query","选定").put("kind","history")).path("history").get(0);
        var selector=json.createObjectNode().put("sourceId",id.toString()).put("sourceVersion",hit.path("sourceVersion").asString())
                .put("fragment",hit.path("fragment").asInt()-1).putNull("quote").put("offset",0);
        assertEquals(fact,run("get",selector).path("history").get(0).path("quote").asString());
        assertTrue(run("get",selector.deepCopy().put("sourceVersion","stale")).path("history").isEmpty());
        assertEquals("INVALID",run("get",selector.deepCopy().putNull("fragment")).path("status").asString());
        assertEquals("SUCCEEDED",run("forget",source(id,fact)).path("status").asString());
        assertTrue(run("get",selector).path("history").isEmpty());
    }
    @Test void characterFallbackResolvesRepeatedDistinctiveHanWithoutReturningGenericOverlaps() {
        String own="我们班叫榆树组。";
        String guest="友人带的班叫金鱼组。";
        var id=say(own);
        saved(run("save",source(id,own).put("statement",own).put("subject","owner").put("subjectMention","我们")));
        saved(run("save",source(say(guest),guest).put("statement",guest).put("subject","other").put("subjectMention","友人")));
        for (int n=0;n<8;n++) {
            String common="材料放进柜子编号"+n+"。";
            saved(run("save",source(say(common),common).put("statement",common)));
        }
        var question=json.createObjectNode().put("query","班级 班号 学生 年级 任教").put("fallbackQuery","带学生 植物园 观察 老师").putNull("subject");
        var retrieval=run("search",question);
        assertEquals("characterOverlap",retrieval.path("queryVariant").asString(),retrieval.toString());
        assertTrue(retrieval.path("revisions").toString().contains("榆树组"));
        assertFalse(retrieval.toString().contains("金鱼组"));
        var noise=run("search",question.deepCopy().put("query","柜架 柜台").put("fallbackQuery","烘焙 陶瓷"));
        assertTrue(noise.path("revisions").isEmpty(),noise.toString());
        assertEquals("SUCCEEDED",run("forget",source(id,own)).path("status").asString());
        assertTrue(run("search",question).path("revisions").isEmpty());
    }
    @Test void historicalQuotationCarriesApplicableCorrectionOnlyWhileItsEvidenceIsAvailable() {
        String first="青花标签一直签飞鸟。", second="改为落款银杏。";
        UUID origin=say(first), changed=say(second);
        UUID id=saved(run("save",source(origin,first).put("statement",first)));
        saved(run("revise",source(changed,second).put("itemId",id.toString()).put("expectedRevision",1).put("statement",second)));
        var query=json.createObjectNode().put("query","飞鸟").put("kind","history");
        var original=run("search",query).path("history").get(0);
        assertEquals(first,original.path("quote").asString());
        var link=original.path("laterApplicableRevisions").get(0);
        assertEquals(id.toString(),link.path("itemId").asString());
        assertEquals(1,link.path("historicalRevision").asInt());
        assertEquals(2,link.path("revision").asInt());
        assertEquals(second,link.path("quote").asString());
        assertEquals("SUCCEEDED",run("forget",source(changed,second)).path("status").asString());
        assertFalse(run("search",query).toString().contains("银杏"));
    }
    @Test void echoedRequestDoesNotSuppressIndependentEvidenceFromTheModelAlternate() {
        String instruction="前轮转动时一直吱呀响，给我拟一条周末办事便签，写清去哪一站、处理什么。";
        String detail="做保养我都送去雨亭工坊。";
        saved(run("save",source(say(instruction),instruction).put("statement","周末需处理前轮转动吱呀响，地点未说明。")));
        saved(run("save",source(say(detail),detail).put("statement","我的单车固定送到雨亭工坊保养。")));
        say(instruction);
        var query=json.createObjectNode().put("query","周末 前轮 自行车 吱呀响 维修站 去哪一站")
                .put("fallbackQuery","修车 办事 车行 单车 前轮 保养").putNull("subject");
        var result=run("search",query);
        assertEquals("reformulation",result.path("queryVariant").asString(),result.toString());
        assertTrue(result.path("revisions").toString().contains("雨亭工坊"));
        var paraphrase=query.deepCopy().put("query","自行车 前轮 吱呀响 修理 店 去哪").put("fallbackQuery","修车 店铺 地点 车站");
        var approximate=run("search",paraphrase);
        assertEquals("characterOverlap",approximate.path("queryVariant").asString(),approximate.toString());
        assertTrue(approximate.path("revisions").toString().contains("雨亭工坊"));
    }
    @Test void privateAvailabilityRevealsOnlyLiveSupportedFactsForThisOwner() {
        assertFalse(service.hasApplicablePrivateMemory(owner));
        String description="纸张默认用米白色。";
        var sourceId=say(description);
        assertFalse(service.hasApplicablePrivateMemory(owner));
        saved(run("save",source(sourceId,description).put("statement",description)));
        assertTrue(service.hasApplicablePrivateMemory(owner));
        assertFalse(service.hasApplicablePrivateMemory(owner+"-other"));
        assertEquals("SUCCEEDED",run("forget",source(sourceId,description)).path("status").asString());
        assertFalse(service.hasApplicablePrivateMemory(owner));
    }
    @Test void broadeningPersonalSearchRequiresCurrentUserEvidenceAndSupportsSharedMatters() {
        String team="共修项目中，组员阿松在回收点领配件。";
        saved(run("save",source(say(team),team).put("statement",team).put("subject","other").put("subjectMention","组员阿松")));
        String mine="我的配件放在书架。";
        saved(run("save",source(say(mine),mine).put("statement",mine).put("subject","owner").put("subjectMention","我")));
        say("明天去哪里拿我的配件？");
        var query=json.createObjectNode().put("query","配件").put("subject","owner");
        var personal=run("search",query);
        assertFalse(personal.toString().contains("回收点"));
        assertEquals("owner",personal.path("searchedSubject").asString());
        jdbc.update("INSERT INTO conversation_model_call(turn_id,sequence,purpose,input_cutoff,message_ids) VALUES(?,1,'INITIAL',1,'[]')",turn);
        jdbc.update("""
                INSERT INTO conversation_tool_call(turn_id,step,batch_index,call_id,tool,access_version,argument_hash,operation_id,state,receipt)
                VALUES(?,1,0,'personal','memory_search',1,'test',?,'SUCCEEDED',CAST(? AS jsonb))
                """,turn,UUID.randomUUID(),personal.toString());
        var broad=query.deepCopy().put("subject","everyone");
        assertEquals("INVALID",run("search",broad).path("status").asString());
        assertEquals("INVALID",run("search",broad.deepCopy().put("scopeBasis","所有人的项目")).path("status").asString());
        say("把共修项目里我和阿松各自去哪领配件整理在一起。");
        var compared=run("search",broad.deepCopy().put("scopeBasis","共修项目里我和阿松各自去哪领配件"));
        assertTrue(compared.toString().contains("回收点") && compared.toString().contains("书架"));
        assertTrue(run("search",broad.deepCopy().put("namedSubject","阿松")).toString().contains("回收点"));
    }
    @Test void recoveredRequestChecksOwnerLiveSourceAndLatestUserDirection() {
        var db=context.getBean(MemoryMapper.class);
        String original="小卓自己在哪个琴房练琴？";
        UUID message=say(original), recovered=UUID.randomUUID();
        jdbc.update("UPDATE conversation_turn SET state='INTERRUPTED' WHERE id=?",turn);
        jdbc.update("""
                INSERT INTO conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,state,resumed_from)
                VALUES(?,?,'CHAT',2,'fixture','memory-test','{}','RUNNING',?)
                """,recovered,conversation,turn);
        assertTrue(db.userNamedSubject(owner,recovered,"小卓"));
        assertEquals(original,db.latestUserInput(owner,recovered));
        assertFalse(db.userNamedSubject(owner+"-other",recovered,"小卓"));
        assertFalse(db.userNamedSubject(owner,recovered,"小龚"));
        assertEquals("SUCCEEDED",run("revoke_source",source(message,original)).path("status").asString());
        assertFalse(db.userNamedSubject(owner,recovered,"小卓"));
        assertNull(db.latestUserInput(owner,recovered));
        // Restore a different eligible original input, then steer the successor.
        say("小庄的排练呢？");
        assertTrue(db.userNamedSubject(owner,recovered,"小庄"));
        jdbc.update("""
                INSERT INTO conversation_message(id,conversation_id,turn_id,sequence,role,client_message_id,text)
                VALUES(?,?,?,3,'user',?,'改问小龚的地点')
                """,UUID.randomUUID(),conversation,recovered,UUID.randomUUID());
        assertFalse(db.userNamedSubject(owner,recovered,"小庄"));
        assertFalse(db.userNamedSubject(owner,recovered,"小龚"));
        jdbc.update("UPDATE conversation_message SET model_step=1 WHERE turn_id=?",recovered);
        assertTrue(db.userNamedSubject(owner,recovered,"小龚"));
        assertFalse(db.userNamedSubject(owner,recovered,"小庄"));
    }
}
