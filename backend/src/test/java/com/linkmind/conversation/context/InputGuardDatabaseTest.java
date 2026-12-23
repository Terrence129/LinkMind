package com.linkmind.conversation.context;

import com.linkmind.account.AccountAccess;
import com.linkmind.agent.tool.AgentTool;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.assistant.OriginMapper;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.work.WorkAccess;
import com.linkmind.memory.PersonalContext;
import com.linkmind.model.ModelClient;
import com.linkmind.model.ModelFailure;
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
import java.util.Map;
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
                    context.getBean(OriginMapper.class), null, context.getBean(ChannelMapper.class), null, null,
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

    @Test void eachExternalContinuationSeesTheWholeAuthorizedExchange() {
        inConversation((turn, mapper, guard, jdbc) -> {
            var id = turn.turnId();
            var session = turn.conversationId();
            jdbc.update("UPDATE conversation SET entry='EXTERNAL',fixture_tools_allowed=false WHERE id=?", session);
            jdbc.update("UPDATE conversation_turn SET entry='EXTERNAL',state='RUNNING' WHERE id=?", id);
            var ids = new java.util.ArrayList<UUID>();
            var operations = new java.util.ArrayList<UUID>();
            for (int step = 1; step <= 3; step++) {
                var reply = mapper.insertMessage(UUID.randomUUID(), session, id, step + 1, "assistant", null, "");
                mapper.insertModelCall(new ConversationMapper.ModelCall(id, step == 1 ? "INITIAL" : "TOOL_CONTINUATION",
                        step, guard.json().writeValueAsString(ids), reply.id(), "[]", guard.json().writeValueAsString(operations),
                        "[]", null, 100, step, null, null));
                ids.add(reply.id());
                for (int i = 0; i < 2; i++) {
                    var operation = UUID.randomUUID();
                    operations.add(operation);
                    mapper.insertTools(List.of(new ConversationMapper.ToolRow(session, operation, id, step, i,
                            "search-" + operation, "web_search", 1, 1, "hash", "PROPOSED", null, null)));
                    mapper.dispatchTool(operation).orElseThrow();
                    mapper.settleTool(operation, "SUCCEEDED", null, "{}").orElseThrow();
                }
                var visible = mapper.listModelContext(session, id, step + 1);
                assertEquals(ids, visible.stream().map(m -> m.id()).toList());
                assertTrue(guard.current(turn, step + 1, guard.versions(visible), false));
            }
            jdbc.update("UPDATE conversation SET fixture_tools_version=2 WHERE id=?", session);
            assertEquals(List.of(ids.getFirst()), mapper.listModelContext(session, id, 4).stream().map(m -> m.id()).toList());
            mapper.endTurn(id, "CANCELLED", "CANCELLED_BY_USER", 60);
            assertEquals("CANCELLED", mapper.listInterruptedTurns(session).get(id).state());
        });
    }

    @Test void streamWritesRespectCorrectionsAndExpiredLeases() {
        inConversation((turn, mapper, guard, jdbc) -> {
            var id = turn.turnId();
            var reply = mapper.insertMessage(UUID.randomUUID(), turn.conversationId(), id, 2, "assistant", null, "");
            mapper.insertModelCall(new ConversationMapper.ModelCall(id, "INITIAL", 1, "[]", reply.id(), "[]", "[]",
                    "[]", null, 100, 1, null, null));
            jdbc.update("UPDATE conversation_turn SET state='RUNNING', worker_until=now()+interval '1 hour' WHERE id=?", id);
            assertTrue(mapper.appendMessageText(id, 1, reply.id(), "first"));
            assertTrue(mapper.appendReasoning(id, 1, 1, "block", "preview"));
            mapper.markSteer(id, 3);
            assertFalse(mapper.appendMessageText(id, 1, reply.id(), "late"));
            assertFalse(mapper.appendReasoning(id, 1, 1, "block", "late"));
            assertTrue(mapper.appendMessageText(id, 3, reply.id(), " second"));
            jdbc.update("UPDATE conversation_turn SET worker_until=now() WHERE id=?", id);
            assertFalse(mapper.appendMessageText(id, 3, reply.id(), "expired"));
            assertFalse(mapper.appendReasoning(id, 3, 1, "block", "expired"));
            assertEquals("first second", jdbc.queryForObject("SELECT text FROM conversation_message WHERE id=?", String.class, reply.id()));
            var events = mapper.listEvents(id, 0);
            assertEquals(List.of("delta", "reasoning", "delta"), events.stream().map(ConversationMapper.EventRow::kind).toList());
            assertEquals(List.of(1L, 2L, 3L), events.stream().map(ConversationMapper.EventRow::sequence).toList());
            assertEquals(reply.id().toString(), guard.json().readTree(events.getFirst().payload()).path("messageId").asString());
            assertEquals(" second", guard.json().readTree(events.getLast().payload()).path("text").asString());
            assertEquals("preview", guard.json().readTree(events.get(1).payload()).path("text").asString());
            assertEquals("preview", jdbc.queryForObject("SELECT text FROM conversation_reasoning WHERE turn_id=?", String.class, id));
        });
    }

    @Test void retryAndBatchKeepTheirInputsOrderAndFirstReceipt() {
        inConversation((turn, mapper, guard, jdbc) -> {
            var id = turn.turnId();
            var reply = mapper.insertMessage(UUID.randomUUID(), turn.conversationId(), id, 2, "assistant", null, "");
            var sources = "[\"" + UUID.randomUUID() + "\"]";
            assertEquals(1, mapper.insertModelCall(new ConversationMapper.ModelCall(id, "INITIAL", 1, "[]", reply.id(),
                    "[]", "[]", sources, null, 100, 1, null, null)));
            mapper.recordAccounting(id, 1, java.math.BigDecimal.ONE, "{\"tokens\":8}", "{\"code\":\"busy\"}");
            assertEquals(2, mapper.insertModelCall(new ConversationMapper.ModelCall(id, "RETRY", 1, "[]", reply.id(),
                    "[]", "[]", sources, null, 99, 1, 1, 250)));
            assertEquals(1, jdbc.queryForObject("""
                    SELECT count(*) FROM conversation_model_call a JOIN conversation_model_call b
                      ON a.turn_id=b.turn_id AND a.sequence=b.retry_of
                    WHERE a.turn_id=? AND a.estimated_cost=1 AND a.usage->>'tokens'='8' AND a.failure_detail->>'code'='busy'
                      AND b.retry_delay_ms=250 AND b.source_message_ids=?::jsonb AND b.estimated_input_tokens=99
                    """, Integer.class, id, sources));
            var proposals = List.of(new Turn.Proposal("b", "lookup", "first"), new Turn.Proposal("a", "lookup", "second"));
            var first = UUID.randomUUID();
            mapper.insertTools(List.of(
                    new ConversationMapper.ToolRow(turn.conversationId(), first, id, 2, 0, "b", "lookup", 1, 1, "first", "PROPOSED", null, null),
                    new ConversationMapper.ToolRow(turn.conversationId(), UUID.randomUUID(), id, 2, 1, "a", "lookup", 1, 1, "second", "PROPOSED", null, null)));
            var existing = mapper.existingProposals(id, proposals);
            proposals.forEach(p -> assertEquals(p, existing.get(p.id())));
            assertEquals(List.of("b", "a"), mapper.listTurnTools(id).stream().map(ConversationMapper.ToolRow::callId).toList());
            assertEquals("DISPATCHED", mapper.dispatchTool(first).orElseThrow().state());
            assertTrue(mapper.dispatchTool(first).isEmpty());
            var saved = mapper.settleTool(first, "SUCCEEDED", null, "{\"value\":1}").orElseThrow();
            assertTrue(mapper.settleTool(first, "FAILED", "LATE", null).isEmpty());
            assertEquals(saved, mapper.findTool(id, "b").orElseThrow());
        });
    }

    @Test void cancellationSettlesOnlyProposalsInOrderAndRecoveryFindsTheOutstandingDispatch() {
        inConversation((turn, mapper, guard, jdbc) -> {
            var id = turn.turnId();
            var chat = turn.conversationId();
            var reply = mapper.newReply(turn);
            mapper.insertModelCall(new ConversationMapper.ModelCall(id, "INITIAL", 1, "[]", reply.id(), "[]", "[]",
                    "[]", null, 100, 1, null, null));
            var rows = java.util.stream.IntStream.range(0, 100).mapToObj(i -> new ConversationMapper.ToolRow(
                    chat, UUID.randomUUID(), id, 1, i, "c" + i, "lookup", 1, 1, "hash", "PROPOSED", null, null)).toList();
            mapper.insertTools(rows);
            var active = rows.get(5).operationId();
            mapper.dispatchTool(active);
            mapper.settleTool(rows.getFirst().operationId(), "SUCCEEDED", null, "{}");
            var journal = new com.linkmind.conversation.turn.TurnJournal(mapper, guard.json(), null, null, 60);
            journal.skipUnstarted(id, "CANCELLED_BY_USER");
            journal.skipUnstarted(id, "SECOND_STOP");
            var skipped = mapper.listTurnTools(id).stream().filter(r -> r.state().equals("SKIPPED")).toList();
            var events = mapper.listEvents(id, 0);
            assertEquals(98, events.size());
            assertEquals(98, skipped.size());
            for (int i = 0; i < events.size(); i++) {
                assertEquals(i + 1, events.get(i).sequence());
                assertEquals("CANCELLED_BY_USER", skipped.get(i).reason());
                assertEquals(guard.json().valueToTree(journal.progress(skipped.get(i))), guard.json().readTree(events.get(i).payload()));
            }
            assertEquals("SUCCEEDED", mapper.findTool(id, "c0").orElseThrow().state());
            assertEquals("DISPATCHED", mapper.findTool(id, "c5").orElseThrow().state());
            assertTrue(mapper.lockOrphan(Set.of("other")).isEmpty());
            assertEquals(id, mapper.lockOrphan(Set.of(turn.owner())).orElseThrow().id());
            mapper.settleTool(active, "SUCCEEDED", null, "{}").orElseThrow();
            assertTrue(mapper.lockOrphan(Set.of(turn.owner())).isEmpty());
            assertEquals(List.of(active), mapper.selectedTools(chat, Set.of(active)).stream()
                    .map(ConversationMapper.ToolRow::operationId).toList());
            assertTrue(mapper.selectedTools(UUID.randomUUID(), Set.of(active)).isEmpty());
        });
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
            mapper.insertModelCall(new ConversationMapper.ModelCall(origin, "INITIAL", 1, "[]", reply.id(), "[]", "[]",
                    "[]", null, null, 1, null, null));
            mapper.insertTools(List.of(new ConversationMapper.ToolRow(main, accepted, origin, 1, 0, "accept", "accept_work", 1, 1, "hash", "PROPOSED", null, null)));
            mapper.settleTool(accepted, "SUCCEEDED", null, "{}");
            jdbc.update("UPDATE conversation SET entry='WORKER' WHERE id=?", turn.conversationId());
            jdbc.update("UPDATE conversation_turn SET entry='WORKER',state='RUNNING',worker_until=now()+interval '1 hour' WHERE id=?", turn.turnId());
            var scope = new AgentTool.Scope(turn, "WORKER", 1, false, true, false);
            var definition = new ModelClient.Definition("lookup", "", guard.json().createObjectNode(), 1);
            var step = new Turn.Step(1, 1, 0, List.of(), null, Turn.Inputs.EMPTY, List.of(definition),
                    List.of(), Map.of(), Map.of(), List.of(), new ConversationContext.Snapshot(scope, List.of(), PersonalContext.EMPTY, null));
            var row = new ConversationMapper.ToolRow(turn.conversationId(), UUID.randomUUID(), turn.turnId(), 1, 0, "read", "lookup", 1, 1, "hash", "PROPOSED", null, null);
            assertFalse(guard.callInputsCurrent(turn, step));
            jdbc.update("""
                    INSERT INTO delegated_work(id,main_id,worker_id,accepted_operation,origin_message_id,title,goal,grant_version,state,last_turn_id,
                        owner_id,origin_conversation_id,origin_grant_version,origin_revision,destination_kind)
                    VALUES(gen_random_uuid(),?,?,?,?,'check','check',1,'ACTIVE',?,?,?,1,?,'OWNER_WEB')
                    """, main, turn.conversationId(), accepted, request.id(), turn.turnId(),turn.owner(),main,request.revision());
            assertTrue(guard.callInputsCurrent(turn, step));
            assertNull(guard.toolDenial(turn, step, row, null, false));
            assertTrue(guard.modelInputsCurrent(turn, step));
            jdbc.update("UPDATE conversation_turn SET steer_through=1 WHERE id=?", turn.turnId());
            assertEquals("STEERED", assertThrows(ModelFailure.class, () -> guard.modelInputsCurrent(turn, step)).getMessage());
            assertEquals("NEW_INPUT", guard.toolDenial(turn, step, row, null, false));
            jdbc.update("UPDATE conversation_turn SET steer_through=0 WHERE id=?", turn.turnId());
            jdbc.update("UPDATE delegated_work SET state='PAUSED' WHERE worker_id=?", turn.conversationId());
            assertFalse(guard.callInputsCurrent(turn, step));
            assertEquals("WORK_ACCESS_CHANGED", guard.toolDenial(turn, step, row, null, false, () -> true));
            jdbc.update("UPDATE delegated_work SET state='ACTIVE' WHERE worker_id=?", turn.conversationId());
            jdbc.update("UPDATE conversation SET fixture_tools_version=2 WHERE id=?", main);
            assertFalse(guard.callInputsCurrent(turn, step));
            jdbc.update("UPDATE delegated_work SET grant_version=2 WHERE worker_id=?", turn.conversationId());
            assertFalse(guard.callInputsCurrent(turn, step)); // Altering only the work cannot upgrade either grant.
            jdbc.update("UPDATE delegated_work SET grant_version=1 WHERE worker_id=?", turn.conversationId());
            jdbc.update("UPDATE conversation SET fixture_tools_version=1 WHERE id=?", main);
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
            mapper.insertModelCall(new ConversationMapper.ModelCall(id, "INITIAL", 1, "[]", source.id(), "[]", "[\"" + operation + "\"]",
                    "[]", null, null, 1, null, null));
            mapper.insertTools(List.of(new ConversationMapper.ToolRow(chat, operation, id, 1, 0, "call", "lookup", 1, 1, "hash", "PROPOSED", null, null)));
            mapper.settleTool(operation, "SUCCEEDED", null, "{}");
            mapper.insertModelCall(new ConversationMapper.ModelCall(id, "FOLLOW_UP", 3, "[\"" + feedback.id() + "\"]", answer.id(), "[]", "[]",
                    "[]", null, null, 2, null, null));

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
