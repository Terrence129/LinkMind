package com.linkmind.channel.telegram;

import com.linkmind.account.AccountAccess;
import com.linkmind.channel.ChannelMapper;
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
record TelegramSession(AccountAccess access, ConversationSchema schema, ChannelMapper channels, TelegramStore store,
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
                UUID connection=UUID.randomUUID();
                if (store.bind(connection,owner,id,username)!=1)
                    throw new ResponseStatusException(HttpStatus.CONFLICT,"此账号已有绑定，请先核对连接");
                var c=channels.connection(owner,connection).orElseThrow();
                store.save(connection,vault.seal(TelegramApi.context(c),token));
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
            var c=channels.lockConnection(owner,input.connection()).filter(row->"telegram".equals(row.application())
                    && row.version()==input.version() && !row.enabled()).orElseThrow(TelegramSession::changed);
            channels.lockOwnerConversations(owner);
            channels.link(c.id(),null,null);
            channels.clearOwnerRequests(c.id());
            channels.cancelPending(c.id(),null);
            channels.cancelWorkNotices(c.id());
            store.cancelNotices(c.id());
            if (store.unbind(c.id(),owner,c.version())!=1) throw changed();
            store.forget(c.id());
        });
        return true;
    }

    static ResponseStatusException changed() {
        return new ResponseStatusException(HttpStatus.CONFLICT,"请先停用并核对最新 Telegram 连接");
    }
}
