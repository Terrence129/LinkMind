package com.linkmind.channel.telegram;

import com.linkmind.account.AccountAccess;
import com.linkmind.connector.oauth.ConnectorVault;
import com.linkmind.conversation.ConversationSchema;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

@RestController
@RequestMapping("/api/channel/telegram")
record TelegramSession(AccountAccess access, ConversationSchema schema, TelegramChannel channel, TelegramStore store,
                       TelegramApi api, ConnectorVault vault, TransactionTemplate tx, org.springframework.core.env.Environment env) {
    private String local(String owner) {
        if (!owner.equals(env.getProperty("LINKMIND_TELEGRAM_OWNER"))) return "";
        return env.getProperty("TELEGRAM_BOT_TOKEN","").strip();
    }

    @GetMapping("/local")
    boolean configured(HttpServletRequest request) {
        return !local(access.requireOwner(request)).isBlank();
    }

    record Credential(String token,boolean local) {
        @Override public String toString() { return "[redacted]"; }
    }
    record Binding(UUID connection,long version) {}

    @PostMapping("/bind")
    Binding bind(HttpServletRequest request,@RequestBody Credential input) {
        String owner=access.requireOwner(request);
        schema.ensureReady();
        String token=input.local() ? local(owner) : input.token()==null ? "" : input.token().strip();
        try {
            var bot=api.identify(token);
            String id=bot.path("id").asString();
            String username=bot.path("username").asString();
            return tx.execute(t->{
                var c=channel.bind(owner,id,username);
                store.save(c.id(),vault.seal(TelegramApi.context(c),token));
                return new Binding(c.id(),c.version());
            });
        } catch (TelegramApi.Failure failure) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,switch (failure.code) {
                case 409 -> "Bot 已配置 Webhook，请改用专属 Bot";
                case 401,404 -> "Bot Token 无效，请在 BotFather 核对";
                default -> "无法验证 Bot，请检查网络后重试";
            });
        }
    }

    @PostMapping("/unbind")
    boolean unbind(HttpServletRequest request,@RequestBody Binding input) {
        String owner=access.requireOwner(request);
        schema.ensureReady();
        tx.executeWithoutResult(t->{
            channel.unbind(owner,input.connection(),input.version());
            store.forget(input.connection());
        });
        return true;
    }
}
