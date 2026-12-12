package com.linkmind.account;

import com.linkmind.connector.oauth.ConnectorVault;
import com.linkmind.conversation.ConversationSchema;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

/** Explicit, one-time installation. A normal signup can never claim an existing workspace. */
@Component
@Profile("!replay & !model-integration")
final class AdminSetup implements ApplicationRunner {
    private final ConversationSchema schema;
    private final AdminSetupMapper db;
    private final TransactionTemplate tx;
    private final Passwords passwords;
    private final ConnectorVault vault;
    private final String initialPassword;

    AdminSetup(ConversationSchema schema, AdminSetupMapper db, TransactionTemplate tx, Passwords passwords,
               ConnectorVault vault, @Value("${LINKMIND_INITIAL_ADMIN_PASSWORD:}") String initialPassword) {
        this.schema = schema;
        this.db = db;
        this.tx = tx;
        this.passwords = passwords;
        this.vault = vault;
        this.initialPassword = initialPassword;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (initialPassword.isEmpty()) return;
        schema.ensureReady();
        String hash = passwords.encode("admin", initialPassword);
        tx.executeWithoutResult(status -> {
            UUID id = UUID.randomUUID();
            if (db.create(id, hash) == 1) migrate(id.toString());
        });
    }

    private void migrate(String owner) {
        db.lockWorkspace();
        if (db.hasUnfinishedTurns()) {
            throw new IllegalStateException("请先等旧工作区的对话结束，再初始化管理员");
        }
        // Rebind authenticated ciphertext before transferring the rows. A wrong key aborts everything.
        for (var row : db.tokens()) {
            String tail = "/" + row.id();
            String value = vault.open("bearer/local" + tail, row.secret());
            db.saveToken(row.id(), vault.seal("bearer/" + owner + tail, value));
        }
        for (var row : db.authorizations()) {
            String tail = ":" + row.reference() + ":" + row.version();
            String value = vault.open("oauth:5:local" + tail, row.sealed());
            db.saveAuthorization(row.reference(), vault.seal("oauth:" + owner.length() + ":" + owner + tail, value));
        }
        for (var row : db.forms()) {
            String tail = "/" + row.connection() + "/" + row.revision() + "/" + row.id() + "/" + digest(row.payload());
            String value = vault.open("mcp-form/local" + tail, row.result());
            db.saveForm(row.id(), vault.seal("mcp-form/" + owner + tail, value));
        }
        db.transfer(owner);
    }

    private static String digest(String payload) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(payload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
