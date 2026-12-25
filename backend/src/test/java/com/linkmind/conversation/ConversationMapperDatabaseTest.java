package com.linkmind.conversation;

import com.linkmind.channel.ChannelMapper;
import com.linkmind.conversation.turn.Turn.WebSearch;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "LINKMIND_MEMORY_DATABASE_TESTS", matches = "1")
@EnabledIfEnvironmentVariable(named = "LINKMIND_MEMORY_TEST_SCHEMA", matches = "memory_test_[a-f0-9]{32}")
@EnabledIfEnvironmentVariable(named = "LINKMIND_DB_PORT", matches = "(?!5432$)[1-9][0-9]{3,4}")
class ConversationMapperDatabaseTest {
    private interface Check {
        void run(ConversationMapper mapper, ChannelMapper channels, JdbcTemplate db);
    }

    private void inTransaction(Check check) {
        var env = System.getenv();
        var schema = env.get("LINKMIND_MEMORY_TEST_SCHEMA");
        var data = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:" + env.get("LINKMIND_DB_PORT")
                + "/linkmind_demo?currentSchema=" + schema,
                env.getOrDefault("LINKMIND_DB_USER", System.getProperty("user.name")), env.getOrDefault("LINKMIND_DB_PASSWORD", ""));
        Flyway.configure().dataSource(data).schemas(schema).load().migrate();
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(DataSource.class, () -> data);
            context.scan("com.linkmind.persistence");
            context.refresh();
            var mapper = context.getBean(ConversationMapper.class);
            var db = new JdbcTemplate(data);
            new TransactionTemplate(new DataSourceTransactionManager(data)).executeWithoutResult(tx -> {
                tx.setRollbackOnly();
                check.run(mapper, context.getBean(ChannelMapper.class), db);
            });
        }
    }

    @Test void followUpsCannotSkipDeferredPrivateInputOrJoinAPreviousGeneration() {
        inTransaction((mapper, channels, db) -> {
            var owner = UUID.randomUUID().toString();
            var chat = mapper.insertChat(owner, UUID.randomUUID()).id();
            var running = UUID.randomUUID();
            mapper.insertTurn(running, chat, "CHAT", 1, "fixture", "local", "{}", WebSearch.AUTO);
            db.update("UPDATE conversation_turn SET state='RUNNING' WHERE id=?", running);
            var queued = UUID.randomUUID();
            mapper.insertTurn(queued, chat, "CHAT", 2, "fixture", "local", "{}", WebSearch.AUTO);
            var message = mapper.insertMessage(UUID.randomUUID(), chat, queued, 2, "user", UUID.randomUUID(), "follow up");
            mapper.setDeferred(queued);
            assertEquals(running, mapper.findPendingTail(chat).orElseThrow().id());
            assertFalse(mapper.needsSteerReceipt(queued, 2, 3));
            db.update("""
                    INSERT INTO finance_private_binding(owner_id,conversation_id,message_id,message_revision,ordinal,slot)
                    VALUES(?,?,?,encode(sha256(convert_to('follow up','UTF8')),'hex'),0,gen_random_uuid())
                    """, owner, chat, message.id());
            assertTrue(mapper.findPendingTail(chat).isEmpty());
            assertTrue(mapper.needsSteerReceipt(queued, 2, 3));
            db.update("UPDATE conversation_turn SET state='CANCELLED',reason='QUEUE_WITHDRAWN' WHERE id=?", queued);
            assertEquals(running, mapper.findPendingTail(chat).orElseThrow().id());
            db.update("""
                    INSERT INTO assistant_preferences(owner_id,revision,display_name,avatar,style,instructions,introduced,generation)
                    VALUES(?,1,'','','','',false,2)
                    """, owner);
            assertTrue(mapper.findPendingTail(chat).isEmpty());
            var fresh = UUID.randomUUID();
            mapper.insertTurn(fresh, chat, "CHAT", 3, "fixture", "local", "{}", WebSearch.AUTO);
            assertEquals(fresh, mapper.findPendingTail(chat).orElseThrow().id());
            db.update("UPDATE conversation_turn SET state='INTERRUPTED' WHERE id=?", running);
            db.update("UPDATE conversation_turn SET state='RUNNING' WHERE id=?", fresh);
            assertTrue(mapper.recoveryCandidates(fresh).isEmpty());
            // A plain Web question may acquire protected material only after dispatch.
            receipt(db, fresh, "financial_data", 1);
            assertTrue(mapper.findPendingTail(chat).isEmpty());
            assertTrue(mapper.needsSteerReceipt(fresh, 3, 4));
        });
    }

    private UUID receipt(JdbcTemplate db, UUID turn, String tool, int version) {
        var operation = UUID.randomUUID();
        db.update("""
                INSERT INTO conversation_model_call(turn_id,sequence,purpose,input_cutoff,message_ids)
                VALUES(?,1,'INITIAL',1,'[]')
                """, turn);
        db.update("""
                INSERT INTO conversation_tool_call(turn_id,step,batch_index,call_id,tool,definition_version,
                    access_version,argument_hash,operation_id,state,receipt)
                VALUES(?,1,0,'web',?,1,?,'hash',?,'SUCCEEDED','{}')
                """, turn, tool, version, operation);
        return operation;
    }

    @Test void eitherMarketGrantInvalidatesTheWholeReadAndLegacyReceiptsStayBlocked() {
        inTransaction((mapper,channels,db)->{
            var owner=UUID.randomUUID().toString();
            var chat=mapper.insertChat(owner,UUID.randomUUID()).id();
            var turn=UUID.randomUUID();
            mapper.insertTurn(turn,chat,"CHAT",1,"fixture","local","{}",WebSearch.AUTO);
            var op=receipt(db,turn,"stock_market",1);
            var catalog=UUID.randomUUID();
            var stock=UUID.randomUUID();
            for (var id:List.of(catalog,stock)) {
                db.update("""
                        INSERT INTO app_connection(id,owner_id,name,account,endpoint,auth,status)
                        VALUES(?,?,'fixture','owner','https://fuyao.aicubes.cn/mcp/meta','NONE','READY')
                        """,id,owner);
                db.update("INSERT INTO finance_market_read(operation_id,dataset,connection_id,revision) VALUES(?,?,?,1)",
                        op,id.equals(catalog)?"identity":"quote",id);
            }
            String stale="SELECT EXISTS(SELECT FROM connector_stale_read WHERE operation_id=?)";
            assertFalse(db.queryForObject(stale,Boolean.class,op));
            db.update("UPDATE app_connection SET status='PAUSED' WHERE id=?",catalog);
            assertTrue(db.queryForObject(stale,Boolean.class,op));
            db.update("UPDATE app_connection SET status='READY' WHERE id=?",catalog);
            db.update("UPDATE app_connection SET version=2 WHERE id=?",stock);
            assertTrue(db.queryForObject(stale,Boolean.class,op));
            var other=UUID.randomUUID();
            mapper.insertTurn(other,chat,"CHAT",2,"fixture","local","{}",WebSearch.AUTO);
            var legacy=receipt(db,other,"connector_call",1);
            db.update("INSERT INTO connector_read VALUES(?,?,1)",legacy,catalog);
            assertTrue(db.queryForObject(stale,Boolean.class,legacy));
        });
    }

    @Test void activityShowsTheChatWorkOnlyWhileBothGrantsMatch() {
        inTransaction((mapper, channels, db) -> {
            var owner = UUID.randomUUID().toString();
            var main = UUID.randomUUID();
            var worker = UUID.randomUUID();
            var chat = mapper.insertChat(owner, UUID.randomUUID()).id();
            db.update("""
                    INSERT INTO conversation(id,owner_id,entry,title,fixture_tools_version)
                    VALUES(?,?,'MAIN','test',3),(?,?,'WORKER','test',3)
                    """, main, owner, worker, owner);
            db.update("UPDATE conversation SET fixture_tools_version=8 WHERE id=?", chat);
            var prior = UUID.randomUUID();
            var active = UUID.randomUUID();
            var task = UUID.randomUUID();
            mapper.insertTurn(prior, chat, "CHAT", 1, "fixture", "local", "{}", WebSearch.AUTO);
            mapper.insertTurn(active, chat, "CHAT", 2, "fixture", "local", "{}", WebSearch.AUTO);
            mapper.insertTurn(task, worker, "WORKER", 1, "fixture", "local", "{}", WebSearch.AUTO);
            db.update("UPDATE conversation_turn SET state='COMPLETED' WHERE id=?", prior);
            db.update("UPDATE conversation_turn SET state='RUNNING' WHERE id=?", active);
            var message = mapper.insertMessage(UUID.randomUUID(), chat, prior, 1, "user", UUID.randomUUID(), "request");
            var work = UUID.randomUUID();
            db.update("""
                    INSERT INTO delegated_work(id,main_id,worker_id,title,goal,grant_version,state,last_turn_id,owner_id,
                        origin_conversation_id,origin_grant_version,destination_kind,accepted_operation,origin_message_id,origin_revision)
                    VALUES(?,?,?,'test','test',3,'ACTIVE',?,?,?,8,'OWNER_WEB',?,?,encode(sha256(convert_to('request','UTF8')),'hex'))
                    """, work, main, worker, task, owner, chat, receipt(db, prior, "accept_work", 8), message.id());
            assertTrue(mapper.searchActivity(owner, chat, active, 2, 8, "", 0, 5).getFirst().contains(work.toString()));
            db.update("UPDATE conversation SET fixture_tools_version=4 WHERE id=?", main);
            assertFalse(mapper.searchActivity(owner, chat, active, 2, 8, "", 0, 5).getFirst().contains(work.toString()));
            db.update("UPDATE conversation SET fixture_tools_version=9 WHERE id=?", chat);
            assertTrue(mapper.searchActivity(owner, chat, active, 2, 8, "", 0, 5).isEmpty());
        });
    }

    @Test void pairedRecoveryCannotInheritWebRequestsOrTheirReceipts() {
        inTransaction((mapper, channels, db) -> {
            var owner = UUID.randomUUID().toString();
            var main = UUID.randomUUID();
            mapper.insertMainIfMissing(owner, main);
            var connection = new ChannelMapper.Connection(owner, "synthetic", "local", true, 1, 0,
                    "fixture", "local", "test", "test", UUID.randomUUID());
            assertEquals(1, channels.enable(connection));
            var peer = new ChannelMapper.Thread(owner, "dm", UUID.randomUUID(), "dm", "direct", "",
                    null, true, null, 0, connection.id());
            channels.createConversation(peer);
            channels.createThread(peer);
            channels.challenge(connection, "dm", "fixture", OffsetDateTime.now().plusMinutes(1));
            channels.link(connection.id(), "dm", "sender");

            var web = UUID.randomUUID();
            var prior = UUID.randomUUID();
            var active = UUID.randomUUID();
            mapper.insertTurn(web, main, "MAIN", 1, "fixture", "local", "{}", WebSearch.AUTO);
            var message = mapper.insertMessage(UUID.randomUUID(), main, web, 1, "user", UUID.randomUUID(), "web");
            var operation = receipt(db, web, "connector_call", 1);
            mapper.requireToolResult(message.id(), operation);
            assertEquals(List.of(operation), mapper.listRequiredToolResults(web));
            for (UUID id : List.of(prior, active)) {
                mapper.insertTurn(id, main, "MAIN", id.equals(prior) ? 2 : 3, "fixture", "local", "{}", WebSearch.AUTO);
                var event = UUID.randomUUID();
                db.update("""
                        INSERT INTO channel_event(id,owner_id,connection_id,thread_id,message_id,sender_id,grant_version,
                            text,owner_turn,turn_id) VALUES(?,?,?,'dm',?,'sender',1,'input',true,?)
                        """, event, owner, connection.id(), id.toString(), id);
                mapper.insertMessage(UUID.randomUUID(), main, id, id.equals(prior) ? 2 : 3, "user", event, "input");
            }
            db.update("UPDATE conversation_turn SET state='INTERRUPTED' WHERE id IN (?,?)", web, prior);
            assertTrue(channels.ownerTurnAllowed(active));
            assertEquals(List.of(prior, active), mapper.listModelContext(main, active, 3).stream().map(m -> m.turnId()).toList());
            assertEquals(List.of(prior), mapper.recoveryCandidates(active));
            // A link recorded before the audience check must not leak into a later request.
            mapper.setRecovery(active, web);
            assertTrue(mapper.recoveryTools(active).isEmpty());
            assertTrue(mapper.originalWrite(active, mapper.findTool(web, "web").orElseThrow()).isEmpty());
            assertTrue(mapper.listRequiredToolResults(active).isEmpty());
        });
    }
}
