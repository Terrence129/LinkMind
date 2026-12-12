package com.linkmind.channel.douyin;

import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.ChannelMapper.Connection;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.account.AccountAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

import java.util.Objects;
import java.util.UUID;

@RestController
@RequestMapping("/api/channel/douyin")
record DouyinSession(DouyinProcess child, AccountAccess access, ConversationSchema schema, ChannelMapper mapper,
                     DouyinAccounts accounts) {

    record Status(String state,UUID generation,String account,boolean enabled,boolean gap,boolean restricted,
                  String lastReceived,String qr) {}
    record Attempt(UUID generation) {}

    @GetMapping
    ResponseEntity<Status> get(HttpServletRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(inspect(access.requireOwner(request)));
    }

    @PostMapping("/{action:login|cancel|logout}")
    ResponseEntity<Status> change(HttpServletRequest request,@PathVariable String action,@RequestBody Attempt attempt) {
        String owner=access.requireOwner(request);
        schema.ensureReady();
        if (!child.authorised(owner) || !child.installed()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        synchronized (child) {
            var current=mapper.application(owner,"douyin");
            if (!Objects.equals(child.generation(),attempt.generation()) ||
                    current.filter(c->!matches(c) || c.enabled()).isPresent())
                throw new ResponseStatusException(HttpStatus.CONFLICT,"请先停用当前连接并刷新账号状态");
            if ("login".equals(action)) child.start(false);
            else child.stop();
            return get(request);
        }
    }

    boolean matches(Connection c) {
        return c.ownerId().equals(child.owner) && c.application().equals("douyin") && c.accountId().equals(child.account);
    }

    Status inspect(String owner) {
        schema.ensureReady();
        if (!child.authorised(owner)) return empty("UNCONFIGURED");
        synchronized (child) {
            var current=mapper.application(owner,"douyin");
            if (current.isPresent() && !matches(current.get())) {
                child.stop();
                return empty("OTHER_ACCOUNT");
            }
            if (!child.installed()) return unavailable("NOT_INSTALLED",current.orElse(null));
            JsonNode response;
            try { response=child.status(); }
            catch (IllegalStateException unavailable) { return unavailable("UNAVAILABLE",current.orElse(null)); }
            String state=response.path("state").asString("UNAVAILABLE");
            if (state.equals("ONLINE")) {
                String identity=response.path("imUid").asString();
                if (current.isEmpty()) {
                    accounts.bind(owner,child.account,identity);
                    current=mapper.application(owner,"douyin");
                }
                if (current.filter(this::matches).filter(c->identity.equals(c.ownUsername())).isEmpty()) {
                    child.stop();
                    return unavailable("ACCOUNT_MISMATCH",current.filter(this::matches).orElse(null));
                }
            }
            String qr=response.path("qr").asString("");
            return new Status(state,child.generation(),current.map(Connection::accountId).orElse(null),
                    current.map(Connection::enabled).orElse(false),response.path("gap").asBoolean(false),
                    response.path("restricted").asBoolean(false),response.path("lastReceived").asString(null),
                    state.equals("SCAN") && qr.length()<500000 && qr.matches("[A-Za-z0-9+/]+=*")?qr:null);
        }
    }

    private Status unavailable(String state,Connection current) {
        return current==null ? empty(state) : new Status(state,child.generation(),current.accountId(),
                current.enabled(),false,false,null,null);
    }

    private Status empty(String state) { return new Status(state,null,null,false,false,false,null,null); }
}
