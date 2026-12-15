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

    record Recovery(int total,int checked,int pending,int recovered,int unanchored,boolean incomplete) {}
    record Status(String state,UUID generation,String account,boolean enabled,boolean gap,boolean restricted,
                  String lastReceived,String qr,String nickname,Binding binding,String web,String webIssue,Recovery recovery,Sender sender) {}
    record Attempt(UUID generation,String account) {}

    @GetMapping
    ResponseEntity<Status> get(HttpServletRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(inspect(access.requireOwner(request),true));
    }

    record Sender(boolean background,boolean visible,String qr,boolean draft,DouyinAccounts.Replies replies) {}
    record Web(UUID generation,Binding binding,String action,String token) {}
    record Draft(String text,String token) {}

    private Connection checked(String owner,Web input) {
        var c=mapper.application(owner,"douyin").filter(this::matches).orElseThrow(DouyinSession::changed);
        if (!child.authorised(owner) || input.generation()==null || !input.generation().equals(child.generation())
                || !new Binding(c).equals(input.binding())) throw changed();
        return c;
    }

    @PostMapping("/web")
    ResponseEntity<Status> web(HttpServletRequest request,@RequestBody Web input) {
        String owner=access.requireOwner(request);
        schema.ensureReady();
        synchronized (child) {
            var c=checked(owner,input);
            if (!c.enabled() || input.action()==null) throw changed();
            boolean enabled=!"off".equals(input.action());
            if (java.util.Set.of("on","off").contains(input.action())) {
                if (accounts.backgroundChoice(c.id(),owner,c.version(),enabled)!=1) throw changed();
            } else if (!java.util.Set.of("verify","resume").contains(input.action()) ||
                    !Boolean.TRUE.equals(accounts.background(c.id()))) throw changed();
            child.call(java.util.Map.of("op","web","enabled",enabled,"visible","verify".equals(input.action()),
                    "account",c.accountId(),"identity",c.ownUsername()));
            return get(request);
        }
    }

    @PostMapping("/draft")
    ResponseEntity<Draft> draft(HttpServletRequest request,@RequestBody Web input) {
        String owner=access.requireOwner(request);
        schema.ensureReady();
        synchronized (child) {
            var c=checked(owner,input);
            if (!c.enabled() || !Boolean.TRUE.equals(accounts.background(c.id()))) throw changed();
            boolean clear="clear".equals(input.action());
            if (clear ? input.token()==null : !"read".equals(input.action())) throw changed();
            var result=child.call(java.util.Map.of("op","draft","account",c.accountId(),"identity",c.ownUsername(),
                    "clear",clear,"token",clear ? input.token() : ""));
            if (!result.path("ok").asBoolean(false))
                throw new ResponseStatusException(HttpStatus.CONFLICT,"草稿已变化或包含非文字内容，请打开验证窗口处理");
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Draft(
                    result.path("text").asString(""),result.path("token").asString("")));
        }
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

    @PostMapping("/{action:login|confirm|cancel|logout|verify}")
    ResponseEntity<Status> change(HttpServletRequest request,@PathVariable String action,@RequestBody Attempt attempt) {
        String owner=access.requireOwner(request);
        schema.ensureReady();
        if (!child.authorised(owner) || !child.installed()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        synchronized (child) {
            var current=mapper.application(owner,"douyin");
            if (!Objects.equals(child.generation(),attempt.generation()) ||
                    current.filter(c->!matches(c) || c.enabled() && !"verify".equals(action)).isPresent())
                throw new ResponseStatusException(HttpStatus.CONFLICT,"请先停用当前连接并刷新账号状态");
            if ("verify".equals(action)) {
                if (!"VERIFY".equals(child.status().path("state").asString(""))) throw changed();
                child.call(java.util.Map.of("op","verifyLogin"));
            } else if ("confirm".equals(action)) {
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

    Status inspect(String owner) { return inspect(owner,false); }

    private Status inspect(String owner,boolean diagnostics) {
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
                            response.path("nickname").asString(null),null,"OFF",null,null,null);
                if (child.pending()!=null || current.filter(this::matches)
                        .filter(c->uid.equals(c.accountId()) && identity.equals(c.ownUsername())).isEmpty()) {
                    child.stop();
                    return unavailable("ACCOUNT_MISMATCH",current.filter(this::matches).orElse(null));
                }
            }
            String qr=response.path("qr").asString("");
            var recovery=response.path("recovery");
            boolean background=current.map(c->accounts.background(c.id())).orElse(false);
            String code=response.path("webQr").asString("");
            var sender=new Sender(background,response.path("visible").asBoolean(false),
                    background && code.length()<500000 && code.matches("[A-Za-z0-9+/]+=*") ? code : null,
                    "DRAFT".equals(response.path("webIssue").asString("")),
                    diagnostics && current.isPresent() ? accounts.replies(owner,current.get().id()) : null);
            return new Status(state,child.generation(),current.map(Connection::accountId).orElse(null),
                    current.map(Connection::enabled).orElse(false),response.path("gap").asBoolean(false),
                    response.path("restricted").asBoolean(false),response.path("lastReceived").asString(null),
                    state.equals("SCAN") && qr.length()<500000 && qr.matches("[A-Za-z0-9+/]+=*")?qr:null,null,
                    current.map(Binding::new).orElse(null),response.path("web").asString("OFF"),
                    "UNVERIFIED".equals(response.path("web").asString("")) ? child.sendBlock() : null,
                    recovery.isObject() ? new Recovery(recovery.path("total").asInt(),recovery.path("checked").asInt(),
                            recovery.path("pending").asInt(),recovery.path("recovered").asInt(),
                            recovery.path("unanchored").asInt(),recovery.path("incomplete").asBoolean(false)) : null,sender);
        }
    }

    private Status unavailable(String state,Connection current) {
        return current==null ? empty(state) : new Status(state,child.generation(),current.accountId(),
                current.enabled(),false,false,null,null,null,new Binding(current),"OFF",null,null,null);
    }

    private Status empty(String state) { return new Status(state,null,null,false,false,false,null,null,null,null,"OFF",null,null,null); }
}
