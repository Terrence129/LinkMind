package com.linkmind.channel.wechat;

import com.linkmind.account.AccountAccess;
import com.linkmind.channel.ChannelInbox;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.conversation.ConversationSchema;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;

import static com.linkmind.channel.wechat.WechatClient.segment;
import static com.linkmind.channel.wechat.WechatMessage.field;
import static com.linkmind.channel.wechat.WechatStore.Install;

/** One protected installation. A pending login has no channel access until the owner checks the identity. */
@RestController
@RequestMapping("/api/wechat/device")
class WechatHost {
    private final AccountAccess access;
    private final ConversationSchema schema;
    private final ChannelMapper channels;
    private final WechatStore store;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final Path root;
    private final boolean replay;
    private volatile Endpoint endpoint;
    interface Service {
        boolean alive();
        String server();
        String base();
        void close();
        JsonNode call(String method,String path,Object body,String id) throws IOException;
        byte[] exchange(String method,String path,Object body,String id) throws IOException;
        default JsonNode get(String path) throws IOException { return call("GET",path,null,null); }
    }
    Service open(Path data,String server) throws IOException {
        return new WechatProcess(json,WechatProcess.directory(root),data,server);
    }
    private volatile Service process;
    private int failures;
    private Instant retry=Instant.MIN;
    private Instant started=Instant.MIN;

    record Endpoint(String owner,String account,String base,String token) {}
    record Device(String state,UUID revision,String username,String qr) {}
    record Command(String action,UUID revision) {}

    WechatHost(AccountAccess access,ConversationSchema schema,ChannelMapper channels,WechatStore store,
               ObjectMapper json,TransactionTemplate tx,Environment env) {
        this.access=access;
        this.schema=schema;
        this.channels=channels;
        this.store=store;
        this.json=json;
        this.tx=tx;
        root=Path.of(env.getRequiredProperty("linkmind.wechat.data")).toAbsolutePath();
        replay=env.matchesProfiles("replay","model-integration");
        if (replay && env.containsProperty("linkmind.replay.wechat.port")) {
            var name="linkmind.replay.wechat.";
            endpoint=new Endpoint(env.getRequiredProperty(name+"owner"),env.getRequiredProperty(name+"account"),
                    "http://127.0.0.1:"+env.getRequiredProperty(name+"port",Integer.class)+"/v1",env.getRequiredProperty(name+"key"));
        }
    }

    Endpoint endpoint() {
        var value=endpoint;
        var child=process;
        return replay || child!=null && child.alive() ? value : null;
    }
    String owner() { var e=endpoint(); return e==null?"":e.owner(); }
    String account() { var e=endpoint(); return e==null?"":e.account(); }

    @GetMapping
    synchronized Device status(HttpServletRequest request,HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
        return status(access.requireWorkspace(request));
    }

    Device status(String owner) {
        if (replay) return new Device(owner().equals(owner)?"REPLAY":"OFF",null,null,null);
        var i=store.installed();
        if (i==null) return empty(owner);
        if (!owner.equals(i.owner())) return new Device("OCCUPIED",null,null,null);
        try { return poll(i); }
        catch (IOException e) { return view(i,"UNAVAILABLE"); }
    }

    private Device empty(String owner) {
        String state=channels.application(owner,"wechat").isPresent()?"MIGRATION":"OFF";
        return new Device(WechatProcess.installed()?state:"MISSING",null,null,null);
    }

    @PostMapping
    synchronized Device change(HttpServletRequest request,HttpServletResponse response,@RequestBody Command change) {
        response.setHeader("Cache-Control","no-store");
        return change(access.requireWorkspace(request),change);
    }

    Device change(String owner,Command change) {
        if (replay || change.action()==null) throw ChannelInbox.missing();
        var i=store.installed();
        if (i!=null && !owner.equals(i.owner())) throw ChannelInbox.missing();
        if (!Objects.equals(change.revision(),i==null?null:i.revision())) throw conflict();
        try {
            if (i==null) {
                if (!WechatProcess.installed()) throw conflict();
                var saved=channels.application(owner,"wechat");
                if ("FRESH".equals(change.action()) && saved.isPresent()) {
                    var id=UUID.randomUUID();
                    var fresh=new Install(owner,id,"lm-"+id,null,"OFF",null,UUID.randomUUID());
                    tx.executeWithoutResult(t->{
                        if (store.create(fresh)!=1) throw conflict();
                        store.archive(owner);
                    });
                    return view(fresh,"OFF");
                }
                if ("IMPORT".equals(change.action()) && saved.isPresent()) {
                    var old=saved.get();
                    i=WechatMigration.prepared(root,old);
                } else {
                    if (!"CONNECT".equals(change.action()) || saved.isPresent()) throw conflict();
                    var id=UUID.randomUUID();
                    i=new Install(owner,id,"lm-"+id,null,"OFF",null,UUID.randomUUID());
                }
                if (store.create(i)!=1) throw conflict();
            }
            if ("REMOVE".equals(change.action())) {
                if (Set.of("LOGIN","LOGOUT").contains(i.state())) throw conflict();
                var prior=i;
                tx.executeWithoutResult(t->{
                    if (store.remove(owner,prior.revision())!=1) throw conflict();
                    store.archive(owner);
                });
                stop();
                return empty(owner);
            }
            if ("CANCEL".equals(change.action()) || "DISCONNECT".equals(change.action())) {
                var paused=save(i,"PAUSED",null);
                endpoint=null;
                try {
                    if (process!=null && process.alive()) {
                        if ("LOGIN".equals(i.state()) && i.operation()!=null)
                            process.call("DELETE",operation(i),null,null);
                        process.call("POST",accountPath(i)+"/auth/disconnect",Map.of(),null);
                    }
                } finally { stop(); }
                return view(paused,"PAUSED");
            }
            if (!Set.of("CONNECT","IMPORT","LOGOUT","CONFIRM").contains(change.action())
                    || "LOGOUT".equals(i.state()) && !"CONNECT".equals(change.action())) throw conflict();
            failures=0;
            retry=Instant.MIN;
            i=start(i);
            switch (change.action()) {
                case "IMPORT","CONNECT" -> {
                    if (Set.of("LOGIN","LOGOUT").contains(i.state())) return poll(i);
                    if (i.server()==null) throw conflict();
                    var status=process.get(accountPath(i));
                    if (authenticated(status) && "online".equals(field(status,"connection"))) {
                        if (channels.application(owner,"wechat").isPresent()) {
                            verify(i,status);
                            i=save(i,"ONLINE",null);
                        } else i=save(i,"CONFIRM",null);
                    } else {
                        i=save(i,"LOGIN",null);
                    }
                }
                case "CONFIRM" -> {
                    if (!"CONFIRM".equals(i.state())) throw conflict();
                    var status=process.get(accountPath(i));
                    if (!"online".equals(field(status,"connection"))) throw conflict();
                    verify(i,status);
                    var current=i;
                    tx.executeWithoutResult(t->{
                        if (channels.application(owner,"wechat").isEmpty() && store.bind(current.revision(),field(status,"ownUsername"))!=1)
                            throw conflict();
                        save(current,"ONLINE",null);
                    });
                    i=store.installed();
                }
                case "LOGOUT" -> {
                    endpoint=null;
                    i=save(i,"LOGOUT",null);
                }
                default -> throw conflict();
            }
            return poll(i);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"微信操作未确认，请刷新核对连接或迁移资料");
        }
    }

    private Install start(Install i) throws IOException {
        if (process!=null && process.alive()) return i;
        stop();
        Path path=root.resolve(i.directory().toString());
        if (i.server()!=null && !Files.isRegularFile(path.resolve("registry.sqlite"),LinkOption.NOFOLLOW_LINKS)) throw new IOException();
        var child=open(path,i.server());
        try {
            var list=child.get("/accounts").path("items");
            if (!list.isArray()) throw new IOException();
            if (list.isEmpty() && i.server()==null)
                child.call("POST","/accounts",Map.of("id",i.account()),null);
            else if (list.size()!=1 || !i.account().equals(field(list.path(0),"id"))) throw new IOException();
            process=child;
            started=Instant.now();
            return i.server()==null?save(i,i.state(),i.operation()):i;
        } catch (IOException | RuntimeException failure) { child.close(); throw failure; }
    }

    private Install save(Install i,String state,String operation) {
        var revision=UUID.randomUUID();
        String server=i.server()==null && process!=null ? process.server() : i.server();
        if (store.change(i.owner(),i.revision(),revision,server,state,operation)!=1) throw conflict();
        return new Install(i.owner(),i.directory(),i.account(),server,state,operation,revision);
    }
    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT,"微信连接或身份已变化，请刷新核对");
    }
    private static String accountPath(Install i) { return "/accounts/"+segment(i.account()); }
    private static String operation(Install i) { return accountPath(i)+"/account-operations/"+segment(i.operation()); }
    private static Device view(Install i,String state) { return new Device(state,i.revision(),null,null); }
    private static boolean authenticated(JsonNode status) {
        return status.path("authenticated").asBoolean(false) && !field(status,"ownUsername").isBlank();
    }
    private void verify(Install i,JsonNode status) {
        if (!authenticated(status) || !i.account().equals(field(status,"id"))) throw conflict();
        channels.application(i.owner(),"wechat").ifPresent(old->{
            if (!old.accountId().equals(i.account()) || !old.ownUsername().equals(field(status,"ownUsername"))
                    || !old.id().equals(i.directory())) throw conflict();
        });
    }

    private Device poll(Install i) throws IOException {
        if (Set.of("OFF","PAUSED","EXPIRED","LOGGED_OUT","FAILED").contains(i.state())) return view(i,i.state());
        if (process==null || !process.alive()) return view(i,"UNAVAILABLE");
        if (i.state().equals("LOGIN") || i.state().equals("LOGOUT")) {
            boolean login=i.state().equals("LOGIN");
            if (i.operation()==null) {
                var op=process.call("POST",accountPath(i)+(login?"/auth/login":"/logout"),
                        login?Map.of("strategy","auto","computerName","LinkMind"):Map.of(),i.revision().toString());
                if (field(op,"id").isBlank()) throw new IOException();
                i=save(i,i.state(),field(op,"id"));
            }
            var op=process.get(operation(i));
            if (!(login?"login":"logout").equals(field(op,"kind")) || !i.account().equals(field(op,"accountId")) || !i.operation().equals(field(op,"id"))) throw new IOException();
            String state=field(op,"state");
            if (Set.of("cancelled","failed","expired","needs_review").contains(state)) {
                i=save(i,login?"EXPIRED":"FAILED",null);
                stop();
                return view(i,i.state());
            }
            if (!"succeeded".equals(state)) {
                var result=op.path("result");
                if (login && "awaiting_scan".equals(state) && result.path("qrAvailable").asBoolean(false)) {
                    long generation=result.path("qrGeneration").asLong(-1);
                    if (generation<0) throw new IOException();
                    byte[] qr=process.exchange("GET",operation(i)+"/qr?generation="+generation,null,null);
                    if (qr.length<8 || !Arrays.equals(Arrays.copyOf(qr,8),new byte[]{(byte)137,80,78,71,13,10,26,10}))
                        throw new IOException();
                    return new Device("SCAN",i.revision(),null,Base64.getEncoder().encodeToString(qr));
                }
                return view(i,i.state());
            }
            i=save(i,login?"CONFIRM":"LOGGED_OUT",null);
            if (!login) { stop(); return view(i,i.state()); }
        }
        var status=process.get(accountPath(i));
        if (!authenticated(status)) {
            endpoint=null;
            return view(i,"LOGIN_REQUIRED");
        }
        try { verify(i,status); }
        catch (ResponseStatusException mismatch) { endpoint=null; return view(i,"MISMATCH"); }
        String state=i.state();
        if (!"online".equals(field(status,"connection"))) {
            endpoint=null;
            return view(i,"RECONNECTING");
        }
        if ("ONLINE".equals(state)) {
            if (endpoint==null) {
                var token=process.call("POST","/tokens",Map.of("name","LinkMind","accounts",List.of(i.account()),
                        "scopes",List.of("read","send","media","read-state")),null);
                if (field(token,"token").isBlank()) throw new IOException();
                endpoint=new Endpoint(i.owner(),i.account(),process.base(),field(token,"token"));
            }
        }
        return new Device(state,i.revision(),field(status,"ownUsername"),null);
    }

    @Scheduled(fixedDelay=4000)
    synchronized void restore() {
        if (replay || Instant.now().isBefore(retry) || failures>=3) return;
        if (!schema.isReady()) {
            if (!Files.isDirectory(root)) return;
            schema.ensureReady();
        }
        var i=store.installed();
        if (i==null || !access.active(i.owner())) { if (process!=null) stop(); return; }
        if (!Set.of("ONLINE","LOGIN","LOGOUT","CONFIRM").contains(i.state())) return;
        try {
            if (process!=null && !process.alive()) { stop(); throw new IOException(); }
            i=start(i);
            poll(i);
            if (Instant.now().isAfter(started.plusSeconds(60))) failures=0;
        } catch (IOException | RuntimeException e) {
            if (++failures>=3) stop();
            retry=Instant.now().plusSeconds(1L<<failures);
        }
    }

    @PreDestroy
    synchronized void stop() {
        endpoint=null;
        if (process!=null) process.close();
        process=null;
    }
}
