package com.linkmind.conversation.context;

import com.linkmind.account.AccountAccess;
import com.linkmind.agent.tool.AgentTool;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.session.SessionAccess;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.work.WorkAccess;
import com.linkmind.memory.PersonalContext;
import com.linkmind.model.ModelClient;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "LINKMIND_MEMORY_DATABASE_TESTS", matches = "1")
@EnabledIfEnvironmentVariable(named = "LINKMIND_MEMORY_TEST_SCHEMA", matches = "memory_test_[a-f0-9]{32}")
class InputGuardDatabaseTest {
    private interface Check {
        void run(Turn turn, ConversationMapper mapper, InputGuard guard, JdbcTemplate jdbc);
    }

    private void inConversation(Check check) {
        var env = System.getenv();
        String schema = env.get("LINKMIND_MEMORY_TEST_SCHEMA");
        var data = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:"
                + env.getOrDefault("LINKMIND_DB_PORT", "5432") + "/linkmind_demo?currentSchema=" + schema,
                env.getOrDefault("LINKMIND_DB_USER", System.getProperty("user.name")), env.getOrDefault("LINKMIND_DB_PASSWORD", ""));
        Flyway.configure().dataSource(data).schemas(schema).load().migrate();
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(DataSource.class, () -> data);
            context.register(AccountAccess.class, ConversationSchema.class);
            context.scan("com.linkmind.persistence");
            context.refresh();
            var mapper = context.getBean(ConversationMapper.class);
            var guard = new InputGuard(mapper, new ObjectMapper(), context.getBean(WorkAccess.class),
                    context.getBean(SessionAccess.class), null, context.getBean(ChannelMapper.class), null, null,
                    context.getBean(AccountAccess.class));
            var jdbc = new JdbcTemplate(data);
            new TransactionTemplate(new DataSourceTransactionManager(data)).executeWithoutResult(tx -> {
                tx.setRollbackOnly();
                var turn = new Turn(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID().toString(), null, null, null);
                jdbc.update("INSERT INTO conversation(id,owner_id,entry,title) VALUES(?,?,'CHAT','snapshot')",
                        turn.conversationId(), turn.owner());
                jdbc.update("""
                        INSERT INTO conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,state)
                        VALUES(?,?,'CHAT',1,'fixture','snapshot','{}','COMPLETED')
                        """, turn.turnId(), turn.conversationId());
                check.run(turn, mapper, guard, jdbc);
            });
        }
    }

    @Test void dispatchRechecksWorkerAndMainEvenWhenTheMaterialSnapshotIsValid() {
        inConversation((turn, mapper, guard, jdbc) -> {
            UUID main = UUID.randomUUID(), origin = UUID.randomUUID(), accepted = UUID.randomUUID();
            jdbc.update("INSERT INTO user_account(id,username,password_hash) VALUES(?::uuid,'scope_test','fixture')", turn.owner());
            mapper.insertMainIfMissing(turn.owner(), main);
            jdbc.update("""
                    INSERT INTO conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,state)
                    VALUES(?,?,'MAIN',1,'fixture','snapshot','{}','COMPLETED')
                    """, origin, main);
            var request = mapper.insertMessage(UUID.randomUUID(), main, origin, 1, "user", UUID.randomUUID(), "check");
            var reply = mapper.insertMessage(UUID.randomUUID(), main, origin, 2, "assistant", null, "accepted");
            mapper.insertModelCall(origin, 1, "INITIAL", 1, "[]", reply.id(), "[]", "[]");
            mapper.insertTool(new ConversationMapper.ToolRow(main, accepted, origin, 1, 0, "accept", "accept_work", 1, 1, "hash", "PROPOSED", null, null));
            mapper.settleTool(accepted, "SUCCEEDED", null, "{}");
            jdbc.update("UPDATE conversation SET entry='WORKER' WHERE id=?", turn.conversationId());
            jdbc.update("UPDATE conversation_turn SET entry='WORKER',state='RUNNING',worker_until=now()+interval '1 hour' WHERE id=?", turn.turnId());
            var scope = new AgentTool.Scope(turn, "WORKER", 1, false, true, false);
            var definition = new ModelClient.Definition("lookup", "", guard.json().createObjectNode(), 1);
            var step = new Turn.Step(1, 1, 0, List.of(), null, Turn.Inputs.EMPTY, List.of(definition), 1,
                    List.of(), Set.of(), Set.of(), List.of(), new ConversationContext.Snapshot(scope, List.of(), PersonalContext.EMPTY, null));
            var row = new ConversationMapper.ToolRow(turn.conversationId(), UUID.randomUUID(), turn.turnId(), 1, 0, "read", "lookup", 1, 1, "hash", "PROPOSED", null, null);
            assertFalse(guard.callInputsCurrent(turn, step));
            jdbc.update("""
                    INSERT INTO delegated_work(id,main_id,worker_id,accepted_operation,origin_message_id,title,goal,grant_version,state,last_turn_id)
                    VALUES(gen_random_uuid(),?,?,?,?,'check','check',1,'ACTIVE',?)
                    """, main, turn.conversationId(), accepted, request.id(), turn.turnId());
            assertTrue(guard.callInputsCurrent(turn, step));
            assertNull(guard.toolDenial(turn, step, row, null, false));
            jdbc.update("UPDATE delegated_work SET state='PAUSED' WHERE worker_id=?", turn.conversationId());
            assertFalse(guard.callInputsCurrent(turn, step));
            assertEquals("WORK_ACCESS_CHANGED", guard.toolDenial(turn, step, row, null, false, () -> true));
            jdbc.update("UPDATE delegated_work SET state='ACTIVE' WHERE worker_id=?", turn.conversationId());
            jdbc.update("UPDATE conversation SET fixture_tools_version=2 WHERE id=?", main);
            assertFalse(guard.callInputsCurrent(turn, step));
            jdbc.update("UPDATE delegated_work SET grant_version=2 WHERE worker_id=?", turn.conversationId());
            assertTrue(guard.callInputsCurrent(turn, step));
            jdbc.update("UPDATE conversation SET deleted_at=now() WHERE id=?", main);
            assertFalse(guard.callInputsCurrent(turn, step));
            jdbc.update("UPDATE conversation SET deleted_at=NULL WHERE id=?", main);
            jdbc.update("UPDATE user_account SET enabled=false WHERE id=?::uuid", turn.owner());
            assertFalse(guard.callInputsCurrent(turn, step));
            jdbc.update("UPDATE user_account SET enabled=true WHERE id=?::uuid", turn.owner());
            assertTrue(guard.callInputsCurrent(turn, step));
            jdbc.update("UPDATE conversation_turn SET worker_until=now() WHERE id=?", turn.turnId());
            assertFalse(guard.callInputsCurrent(turn, step));
            assertEquals("CANCELLED_BY_USER", guard.toolDenial(turn, step, row, null, false, () -> true));
        });
    }

    @Test void longHistoryIsReadOnceAndOnlySelectedVersionsMustRemainCurrent() {
        inConversation((turn, mapper, guard, jdbc) -> {
            jdbc.update("""
                    INSERT INTO conversation_message(id,conversation_id,turn_id,sequence,role,client_message_id,text)
                    SELECT gen_random_uuid(),?,?,n,'user',gen_random_uuid(),repeat('上下文🍽️', 256) || n
                    FROM generate_series(1,200) n
                    """, turn.conversationId(), turn.turnId());
            var history = mapper.listModelContext(turn.conversationId(), turn.turnId(), 200);
            assertEquals(200, history.size());
            String prefix = guard.versions(history.subList(0, 100));
            String tail = guard.versions(List.of(history.getLast()));
            assertTrue(guard.current(turn, 200, prefix, true));
            assertFalse(guard.current(turn, 200, tail, true));
            assertFalse(guard.current(turn, 199, tail, false));
            assertEquals(history.subList(198, 200), mapper.steerMessages(turn.conversationId(), turn.turnId(), 200, 198));
            assertTrue(guard.current(turn, 200, tail, false));
            jdbc.update("UPDATE conversation_message SET text = 'revised' WHERE id = ?", history.getLast().id());
            assertFalse(guard.current(turn, 200, tail, false));
            assertTrue(guard.current(turn, 200, prefix, true));
            jdbc.update("UPDATE conversation_message SET text = 'changed source' WHERE id = ?", history.getFirst().id());
            assertFalse(guard.current(turn, 200, prefix, true));
        });
    }

    @Test void feedbackAndQuotesLoseAccessWithTheirSourceWithoutDeletingTheOwnersHistory() {
        inConversation((turn, mapper, guard, jdbc) -> {
            UUID chat = turn.conversationId(), id = turn.turnId(), operation = UUID.randomUUID();
            var source = mapper.insertMessage(UUID.randomUUID(), chat, id, 1, "assistant", null, "source");
            var feedback = mapper.insertMessage(UUID.randomUUID(), chat, id, 2, "user", UUID.randomUUID(), "correct it");
            var quote = mapper.insertMessage(UUID.randomUUID(), chat, id, 3, "user", UUID.randomUUID(), "explain");
            var answer = mapper.insertMessage(UUID.randomUUID(), chat, id, 4, "assistant", null, "dependent");
            var next = mapper.insertMessage(UUID.randomUUID(), chat, id, 5, "user", UUID.randomUUID(), "unrelated");
            jdbc.update("INSERT INTO conversation_feedback VALUES (?,?,?)", feedback.id(), source.id(), source.revision());
            jdbc.update("INSERT INTO conversation_quote VALUES (?,?,?,0,6,'source')", quote.id(), source.id(), source.revision());
            mapper.insertModelCall(id, 1, "INITIAL", 1, "[]", source.id(), "[]", "[\"" + operation + "\"]");
            mapper.insertTool(new ConversationMapper.ToolRow(chat, operation, id, 1, 0, "call", "lookup", 1, 1, "hash", "PROPOSED", null, null));
            mapper.settleTool(operation, "SUCCEEDED", null, "{}");
            mapper.insertModelCall(id, 2, "FOLLOW_UP", 3, "[\"" + feedback.id() + "\"]", answer.id(), "[]", "[]");

            var submitted = guard.versions(List.of(feedback, quote));
            var history = mapper.listMessages(chat);
            assertEquals(history, mapper.listModelContext(chat, id, 5));
            assertTrue(guard.current(turn, 5, submitted, false));
            jdbc.update("UPDATE conversation_message SET text='changed' WHERE id=?", source.id());
            assertFalse(guard.current(turn, 5, submitted, false));
            jdbc.update("UPDATE conversation_message SET text='source' WHERE id=?", source.id());
            jdbc.update("UPDATE conversation SET fixture_tools_version=2 WHERE id=?", chat);
            assertFalse(guard.current(turn, 5, submitted, false));
            assertFalse(guard.current(turn, 5, guard.versions(history), true));
            assertEquals(List.of(next), mapper.listModelContext(chat, id, 5));
            assertEquals(List.of(next), mapper.steerMessages(chat, id, 5, 1));
            assertEquals(history, mapper.listMessages(chat));
        });
    }
}
