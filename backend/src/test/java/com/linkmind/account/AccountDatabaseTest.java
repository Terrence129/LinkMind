package com.linkmind.account;

import com.linkmind.connector.oauth.ConnectorVault;
import com.linkmind.conversation.ConversationSchema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class AccountDatabaseTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "LINKMIND_ACCOUNT_TESTS", matches = "1")
    void migrationRollsBackOnWrongKeyAndRunsExactlyOnce() {
        String namespace = "account_check_" + UUID.randomUUID().toString().replace("-", "");
        var env = System.getenv();
        var data = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:" + env.getOrDefault("LINKMIND_DB_PORT", "5432")
                + "/linkmind_demo?currentSchema=" + namespace, env.getOrDefault("LINKMIND_DB_USER", System.getProperty("user.name")),
                env.getOrDefault("LINKMIND_DB_PASSWORD", ""));
        var db = new JdbcTemplate(data);
        db.execute("CREATE SCHEMA " + namespace);
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(DataSource.class, () -> data);
            context.scan("com.linkmind.persistence");
            context.refresh();
            var accounts = context.getBean(AccountMapper.class);
            var migration = context.getBean(AdminSetupMapper.class);
            var tx = new TransactionTemplate(new DataSourceTransactionManager(data));
            var schema = new ConversationSchema(data);
            var passwords = new Passwords();
            var vault = vault();
            String secret = UUID.randomUUID().toString();
            assertFalse(accounts.installed());
            schema.ensureReady();
            UUID connection = UUID.randomUUID();
            db.update("""
                    INSERT INTO conversation(id,owner_id,entry,title) VALUES
                    (gen_random_uuid(),'local','MAIN','old'),(gen_random_uuid(),'other','MAIN','untouched')
                    """);
            db.update("""
                    INSERT INTO app_connection(id,owner_id,name,account,endpoint,auth,secret,status)
                    VALUES(?,'local','demo','fixture','https://example.test','TOKEN',?,'READY')
                    """, connection, vault.seal("bearer/local/" + connection, secret));
            db.update("""
                    INSERT INTO connector_oauth(owner_id,reference,state_hash,status,sealed,expires_at)
                    VALUES('local','fixture','fixture','PENDING',?,now())
                    """, vault.seal("oauth:5:local:fixture:0", secret));
            String password = UUID.randomUUID().toString();
            var bad = new AdminSetup(schema, migration, tx, passwords, vault(), password);
            assertThrows(IllegalStateException.class, () -> bad.run(null));
            assertNull(accounts.find("admin"));
            assertEquals("local", db.queryForObject("SELECT owner_id FROM conversation WHERE title='old'", String.class));
            new AdminSetup(schema, migration, tx, passwords, vault, password).run(null);
            var admin = accounts.find("ADMIN");
            String owner = admin.owner();
            assertEquals("ADMIN", admin.role());
            assertTrue(passwords.matches(password, admin.hash()));
            assertEquals(owner, db.queryForObject("SELECT owner_id FROM conversation WHERE title='old'", String.class));
            assertEquals("other", db.queryForObject("SELECT owner_id FROM conversation WHERE title='untouched'", String.class));
            assertEquals(secret, vault.open("bearer/" + owner + "/" + connection,
                    db.queryForObject("SELECT secret FROM app_connection WHERE owner_id=?", String.class, owner)));
            assertEquals(secret, vault.open("oauth:" + owner.length() + ":" + owner + ":fixture:0",
                    db.queryForObject("SELECT sealed FROM connector_oauth WHERE owner_id=?", String.class, owner)));
            new AdminSetup(schema, migration, tx, passwords, vault, UUID.randomUUID().toString()).run(null);
            assertEquals(admin, accounts.find("admin"));
            assertEquals(0, accounts.setEnabled(owner, false));

            var access = new AccountAccess(accounts, new ConversationSchema(data), Optional.empty());
            assertTrue(access.active(owner));
            assertFalse(access.active("local"));
            assertEquals(Set.of(owner), access.owners());
            var user = accounts.register("demo", passwords.encode("demo", secret));
            assertEquals("USER", user.role());
            assertNull(accounts.register("DEMO", user.hash()));
            assertEquals(Set.of(owner, user.owner()), access.owners());
            assertEquals(1, accounts.setEnabled(user.owner(), false));
            assertFalse(access.active(user.owner()));
            assertEquals(1, accounts.setEnabled(user.owner(), true));
            assertFalse(accounts.current(user.owner(), user.version(), user.role()));
        } finally {
            db.execute("DROP SCHEMA " + namespace + " CASCADE");
        }
    }

    private static ConnectorVault vault() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return new ConnectorVault(Base64.getEncoder().encodeToString(key), "unused");
    }
}
