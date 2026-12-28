package com.linkmind.channel.clawbot;

import com.linkmind.account.AccountAccess;
import com.linkmind.channel.ChannelInbox;
import com.linkmind.connector.oauth.ConnectorVault;
import com.linkmind.conversation.ConversationSchema;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/channel/clawbot")
record ClawBotSession(AccountAccess access,ConversationSchema schema,ClawBotChannel channel,ClawBotStore store,
                      ClawBotApi api,ConnectorVault vault,TransactionTemplate tx) {
    record Scan(UUID attempt,String content) {
        @Override public String toString() { return "[QR]"; }
    }
    record Check(UUID attempt,String pin) {
        @Override public String toString() { return "[redacted]"; }
    }
    record Binding(UUID connection,long version) {}

    @ExceptionHandler(ClawBotApi.Failure.class)
    @ResponseStatus(HttpStatus.BAD_GATEWAY)
    java.util.Map<String,String> unavailable() {
        return java.util.Map.of("message","无法核对微信 ClawBot 登录状态，请检查网络后重试。");
    }

    @PostMapping("/login")
    Scan start(HttpServletRequest request) {
        String owner=access.requireOwner(request);
        schema.ensureReady();
        if (channel.configuredFor(owner)) throw changed();
        var qr=api.qr();
        String handle=qr.path("qrcode").asString("");
        String content=qr.path("qrcode_img_content").asString("");
        if (ClawBotApi.error(qr)!=0 || handle.isBlank() || content.isBlank() || content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>2200)
            throw new ClawBotApi.Failure(0);
        UUID attempt=UUID.randomUUID();
        store.expire();
        store.begin(owner,attempt,vault.seal("clawbot:"+owner+":"+attempt,handle),ClawBotApi.ORIGIN);
        return new Scan(attempt,content);
    }

    @PostMapping("/poll")
    java.util.Map<String,String> poll(HttpServletRequest request,@RequestBody Check input) {
        String owner=access.requireOwner(request);
        schema.ensureReady();
        if (input.pin()!=null && !input.pin().matches("[0-9]{1,16}"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"请输入微信显示的数字验证码");
        var login=store.login(owner,input.attempt());
        if (login==null) return java.util.Map.of("status","expired");
        String qr=vault.open("clawbot:"+owner+":"+input.attempt(),login.cipher());
        JsonNode response;
        try {
            response=api.status(login.origin(),qr,input.pin());
        } catch (ClawBotApi.Failure soft) {
            return java.util.Map.of("status","retry");
        }
        String state=response.path("status").asString("");
        if (state.contains("need_verifycode")) return java.util.Map.of("status","pin");
        return java.util.Map.of("status",switch (state) {
            case "confirmed" -> {
                if (ClawBotApi.error(response)!=0) throw new ClawBotApi.Failure(0);
                if (!access.requireOwner(request).equals(owner)) throw changed();
                bind(owner,input.attempt(),response);
                yield "confirmed";
            }
            case "scaned_but_redirect" -> {
                store.redirect(owner,input.attempt(),ClawBotApi.origin("https://"+response.path("redirect_host").asString("")));
                yield "scaned";
            }
            case "wait","scaned" -> state;
            case "expired","verify_code_blocked","binded_redirect" -> {
                store.finish(owner,input.attempt());
                yield state;
            }
            default -> throw new ClawBotApi.Failure(0);
        });
    }

    private void bind(String owner,UUID attempt,JsonNode response) {
        String bot=response.path("ilink_bot_id").asString("");
        String peer=response.path("ilink_user_id").asString("");
        String token=response.path("bot_token").asString("");
        String origin=ClawBotApi.origin(response.path("baseurl").asString(ClawBotApi.ORIGIN));
        if (!bot.matches("[A-Za-z0-9_.@-]{1,256}") || !peer.matches("[A-Za-z0-9_.@-]{1,256}")
                || peer.equals(bot) || !token.matches("[!-~]{1,8192}")) throw new ClawBotApi.Failure(0);
        tx.executeWithoutResult(t->{
            // Cancelling, replacing or expiring the QR invalidates even a late confirmed response.
            if (store.finish(owner,attempt)!=1 || !access.active(owner)) throw changed();
            var c=channel.bind(owner,bot,bot);
            store.save(c.id(),peer,origin,vault.seal(ClawBotApi.key(c),token));
            var contact=new ChannelInbox.Peer(peer,"direct","我的微信");
            channel.inbox().syncDirectory(c,List.of(new ChannelInbox.DirectoryPage("direct",List.of(contact),true)),
                    Set.of(),OffsetDateTime.now());
        });
    }

    @PostMapping("/cancel")
    boolean cancel(HttpServletRequest request,@RequestBody Check input) {
        String owner=access.requireOwner(request);
        schema.ensureReady();
        return store.finish(owner,input.attempt())==1;
    }

    @PostMapping("/unbind")
    boolean unbind(HttpServletRequest request,@RequestBody Binding input) {
        String owner=access.requireOwner(request);
        schema.ensureReady();
        tx.executeWithoutResult(t->{
            channel.unbind(owner,input.connection(),input.version());
            store.remove(input.connection());
            store.forget(input.connection());
        });
        return true;
    }

    private static ResponseStatusException changed() {
        return new ResponseStatusException(HttpStatus.CONFLICT,"微信 ClawBot 绑定已变化，请刷新后核对。");
    }
}
