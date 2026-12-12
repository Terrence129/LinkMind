package com.linkmind.conversation.context;

import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.turn.Turn;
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
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "LINKMIND_MEMORY_DATABASE_TESTS", matches = "1")
@EnabledIfEnvironmentVariable(named = "LINKMIND_MEMORY_TEST_SCHEMA", matches = "memory_test_[a-f0-9]{32}")
class InputGuardDatabaseTest {
    @Test void longHistoryIsReadOnceAndOnlySelectedVersionsMustRemainCurrent() {
        var env = System.getenv();
        String schema = env.get("LINKMIND_MEMORY_TEST_SCHEMA");
        var data = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:"
                + env.getOrDefault("LINKMIND_DB_PORT", "5432") + "/linkmind_demo?currentSchema=" + schema,
                env.getOrDefault("LINKMIND_DB_USER", System.getProperty("user.name")), env.getOrDefault("LINKMIND_DB_PASSWORD", ""));
        Flyway.configure().dataSource(data).schemas(schema).load().migrate();
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(DataSource.class, () -> data);
            context.scan("com.linkmind.persistence");
            context.refresh();
            var mapper = context.getBean(ConversationMapper.class);
            var guard = new InputGuard(mapper, new ObjectMapper(), null, null, null, null, null, null);
            var jdbc = new JdbcTemplate(data);
            new TransactionTemplate(new DataSourceTransactionManager(data)).executeWithoutResult(tx -> {
                tx.setRollbackOnly();
                var turn = new Turn(UUID.randomUUID(), UUID.randomUUID(), "snapshot-" + UUID.randomUUID(), null, null, null);
                jdbc.update("INSERT INTO conversation(id,owner_id,entry,title) VALUES(?,?,'CHAT','snapshot')",
                        turn.conversationId(), turn.owner());
                jdbc.update("""
                        INSERT INTO conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,state)
                        VALUES(?,?,'CHAT',1,'fixture','snapshot','{}','COMPLETED')
                        """, turn.turnId(), turn.conversationId());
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
    }
}
