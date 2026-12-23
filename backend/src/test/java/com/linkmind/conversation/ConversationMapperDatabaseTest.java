package com.linkmind.conversation;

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
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "LINKMIND_MEMORY_DATABASE_TESTS", matches = "1")
@EnabledIfEnvironmentVariable(named = "LINKMIND_MEMORY_TEST_SCHEMA", matches = "memory_test_[a-f0-9]{32}")
@EnabledIfEnvironmentVariable(named = "LINKMIND_DB_PORT", matches = "(?!5432$)[1-9][0-9]{3,4}")
class ConversationMapperDatabaseTest {
    @Test void followUpsCannotSkipDeferredPrivateInputOrJoinAPreviousGeneration() {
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
            });
        }
    }
}
