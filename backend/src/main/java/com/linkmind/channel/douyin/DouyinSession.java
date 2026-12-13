package com.linkmind.channel.douyin;

import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.ChannelMapper.Connection;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.account.AccountAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

import java.util.Objects;
import java.util.UUID;

@RestController
@RequestMapping("/api/channel/douyin")
record DouyinSession(DouyinProcess child, AccountAccess access, ConversationSchema schema, ChannelMapper mapper,
                     DouyinAccounts accounts, TransactionTemplate tx) {

    record Binding(UUID connection,long version) {
        Binding(Connection c) { this(c.id(),c.version()); }
    }

    record Status(String state,UUID generation,String account,boolean enabled,boolean gap,boolean restricted,
                  String lastReceived,String qr,String nickname,Binding binding) {}
    record Attempt(UUID generation,String account) {}

    @GetMapping
    ResponseEntity<Status> get(HttpServletRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(inspect(access.requireOwner(request)));
    }

    @PostMapping("/unbind")
    ResponseEntity<Status> unbind(HttpServletRequest request,@RequestBody Binding binding) {
        String owner=access.requireOwner(request);
        schema.ensureReady();
        if (!child.authorised(owner)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        synchronized (child) {
            tx.executeWithoutResult(ignored -> {
                var c=mapper.lockConnection(owner,binding.connection())
                        .filter(this::matches).filter(row->row.version()==binding.version())
                        .orElseThrow(DouyinSession::changed);
                mapper.lockOwnerConversations(owner);
                mapper.link(c.id(),null,null);
                mapper.clearOwnerRequests(c.id());
                mapper.cancelPending(c.id(),null);
                mapper.cancelWorkNotices(c.id());
                accounts.cancelNotices(c.id());
                if (accounts.unbind(owner,c.id(),c.version())!=1) throw changed();
            });
            child.stop();
            return get(request);
        }
    }

    private static ResponseStatusException changed() {
        return new ResponseStatusException(HttpStatus.CONFLICT,"绑定或权限已变化，请刷新后重新核对");
    }

    @PostMapping("/{action:login|confirm|cancel|logout}")
    ResponseEntity<Status> change(HttpServletRequest request,@PathVariable String action,@RequestBody Attempt attempt) {
        String owner=access.requireOwner(request);
        schema.ensureReady();
        if (!child.authorised(owner) || !child.installed()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        synchronized (child) {
            var current=mapper.application(owner,"douyin");
            if (!Objects.equals(child.generation(),attempt.generation()) ||
                    current.filter(c->!matches(c) || c.enabled()).isPresent())
                throw new ResponseStatusException(HttpStatus.CONFLICT,"请先停用当前连接并刷新账号状态");
            if ("confirm".equals(action)) {
                if (current.isPresent() || child.pending()==null)
                    throw new ResponseStatusException(HttpStatus.CONFLICT,"请重新核对扫码账号");
                var status=child.status();
                String uid=status.path("uid").asString("");
                if (!"ONLINE".equals(status.path("state").asString("")) || !uid.equals(attempt.account()))
                    throw new ResponseStatusException(HttpStatus.CONFLICT,"扫码已失效或账号已变化");
                if (accounts.bind(child.pending(),owner,uid,status.path("imUid").asString())!=1) {
                    child.stop();
                    throw new ResponseStatusException(HttpStatus.CONFLICT,"该账号已有绑定，请核对账号");
                }
                child.bound();
            } else if ("login".equals(action)) child.start(current.orElse(null),false);
            else child.stop();
            return get(request);
        }
    }

    boolean matches(Connection c) {
        return c.ownerId().equals(child.owner) && c.application().equals("douyin") && child.accepts(c.accountId());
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
                String uid=response.path("uid").asString();
                if (current.isEmpty() && child.pending()!=null)
                    return new Status("CONFIRM",child.generation(),uid,false,false,false,null,null,
                            response.path("nickname").asString(null),null);
                if (child.pending()!=null || current.filter(this::matches)
                        .filter(c->uid.equals(c.accountId()) && identity.equals(c.ownUsername())).isEmpty()) {
                    child.stop();
                    return unavailable("ACCOUNT_MISMATCH",current.filter(this::matches).orElse(null));
                }
            }
            String qr=response.path("qr").asString("");
            return new Status(state,child.generation(),current.map(Connection::accountId).orElse(null),
                    current.map(Connection::enabled).orElse(false),response.path("gap").asBoolean(false),
                    response.path("restricted").asBoolean(false),response.path("lastReceived").asString(null),
                    state.equals("SCAN") && qr.length()<500000 && qr.matches("[A-Za-z0-9+/]+=*")?qr:null,null,
                    current.map(Binding::new).orElse(null));
        }
    }

    private Status unavailable(String state,Connection current) {
        return current==null ? empty(state) : new Status(state,child.generation(),current.accountId(),
                current.enabled(),false,false,null,null,null,new Binding(current));
    }

    private Status empty(String state) { return new Status(state,null,null,false,false,false,null,null,null,null); }
}
