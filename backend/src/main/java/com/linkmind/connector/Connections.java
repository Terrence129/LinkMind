package com.linkmind.connector;

import com.linkmind.connector.ConnectorMapper.Account;
import com.linkmind.connector.catalog.AppCatalog;
import com.linkmind.connector.finance.Longbridge;
import com.linkmind.connector.oauth.ConnectorOAuth;
import com.linkmind.connector.oauth.ConnectorVault;
import com.linkmind.connector.protocol.ConnectorHttp;
import com.linkmind.connector.protocol.Credential;
import com.linkmind.connector.protocol.ConnectorTransport.Tool;
import com.linkmind.connector.protocol.ConnectorTransport;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.JsonNode;
import java.util.*;

@Service
public class Connections {
    public record View(UUID id,String name,String account,String endpoint,String auth,String kind,String status,
                       long version,List<Tool> tools,List<String> allowed,List<String> automatic,String error,UUID credentialId,
                       String serviceId,String appScope) {}
    public String application(View view) {
        var bundle=view.serviceId()==null?null:catalog.bundle(view.serviceId());
        return bundle==null?view.name():bundle.name();
    }

    public record Setup(String appId,String name,String account,String endpoint,String auth,String token,String spec,
                        UUID requestId,Boolean resume) {
        public Setup { resume=Boolean.TRUE.equals(resume); }
        public Setup(String appId,String name,String account,String endpoint,String auth,String token,String spec,UUID requestId) {
            this(appId,name,account,endpoint,auth,token,spec,requestId,false);
        }
    }
    public record Login(View connection,UUID requestId) {}
    public record Selection(String id,String endpoint) {}
    public record Batch(Setup setup,List<Selection> services,UUID reuse,Long version) {}
    public record Change(long version,List<String> allowed,List<String> automatic,UUID requestId,String token,Boolean enableAll) {}
    public record Result(View connection,String authorizationUrl) {}
    public record Target(Account account,Tool tool,String key,boolean automatic) {}

    private final ConnectorMapper db;
    private final ConnectorTransport transport;
    private final ConnectorHttp http;
    private final ConnectorVault vault;
    private final ConnectorOAuth oauth;
    private final AppCatalog catalog;
    private final ObjectMapper json;
    private final TransactionTemplate tx;

    Connections(ConnectorMapper db,ConnectorTransport transport,ConnectorHttp http,ConnectorVault vault,
                ConnectorOAuth oauth,AppCatalog catalog,ObjectMapper json,TransactionTemplate tx) {
        this.db=db;
        this.transport=transport;
        this.http=http;
        this.vault=vault;
        this.oauth=oauth;
        this.catalog=catalog;
        this.json=json;
        this.tx=tx;
    }

    public static String required(String value,int length) {
        if (value==null || value.isBlank() || value.length()>length || value.indexOf(0)>=0)
            throw new IllegalArgumentException("请检查必填项和内容长度");
        return value.strip();
    }

    public static void check(boolean condition) {
        if (!condition) throw new IllegalArgumentException("请检查连接、授权范围与当前版本");
    }

    public static IllegalArgumentException missing() {
        return new IllegalArgumentException("目标已失效或不可用，请刷新后重试");
    }

    // Cache parsed metadata, never an Account, token or a permission decision.
    private record SchemaKey(String owner, UUID id, long version) {}
    private final Map<SchemaKey,List<Tool>> schemas = Collections.synchronizedMap(
            new LinkedHashMap<>(128,0.75f,true) {
                @Override protected boolean removeEldestEntry(Map.Entry<SchemaKey,List<Tool>> entry) {
                    return size()>128;
                }
            });
    private List<Tool> definitions(Account a) {
        if (!"READY".equals(a.status()) || a.tools().length()>262144) return List.of(json.readValue(a.tools(),Tool[].class));
        var key=new SchemaKey(a.owner(),a.id(),a.version());
        return schemas.computeIfAbsent(key, ignored -> List.of(json.readValue(a.tools(),Tool[].class)));
    }

    public View view(Account a) {
        String error=a.error();
        if ("OAUTH".equals(a.auth()) && Set.of("READY","REVIEW","PAUSED").contains(a.status())) {
            try {
                error=oauth.warning(a.owner(),a.secret());
            } catch (ConnectorOAuth.AuthorizationLost lost) {
                return new View(a.id(),a.name(),a.account(),a.endpoint(),a.auth(),a.spec()==null?"MCP":"OPENAPI",
                        "INVALID",a.version(),List.of(),List.of(),List.of(),lost.getMessage(),a.credentialId(),a.serviceId(),appScope(a));
            }
        }
        return grant(a,error);
    }

    // Resolve versioned grants independently of token lifetime. Dispatch obtains the
    // current credential so even a mid-turn expiry produces a typed operation receipt.
    private View grant(Account a,String error) {
        return new View(a.id(),a.name(),a.account(),a.endpoint(),a.auth(),a.spec()==null?"MCP":"OPENAPI",
                a.status(),a.version(),definitions(a),
                List.of(json.readValue(a.allowed(),String[].class)),List.of(json.readValue(a.automatic(),String[].class)),error,a.credentialId(),a.serviceId(),appScope(a));
    }

    // Read current grant versions first. A stale snapshot cannot authorize dispatch.
    private final Map<SchemaKey,View> readyViews=Collections.synchronizedMap(new LinkedHashMap<>(64,0.75f,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<SchemaKey,View> entry) { return size()>128; }
    });
    // Keep the saved grant in settings and the cache. Only advertise effective automatic reads to the agent.
    public List<View> forAgent(String owner,boolean onlyReady) {
        var rows=views(owner,onlyReady).stream().filter(a -> !FinancialEndpoints.restricted(a.endpoint())).toList();
        if (rows.stream().noneMatch(a->!a.automatic().isEmpty())) return rows;
        var modes=preferences(owner);
        if (modes.isEmpty()) return rows;
        return rows.stream().map(a->{
            if (a.automatic().isEmpty() || !"ASK".equals(mode(modes,a.id(),a.credentialId(),a.appScope()))) return a;
            return new View(a.id(),a.name(),a.account(),a.endpoint(),a.auth(),a.kind(),a.status(),a.version(),
                    a.tools(),a.allowed(),List.of(),a.error(),a.credentialId(),a.serviceId(),a.appScope());
        }).toList();
    }

    public List<View> list(String owner) {
        return views(owner,false);
    }

    private List<View> views(String owner,boolean onlyReady) {
        var views=new LinkedHashMap<UUID,View>();
        var missing=new ArrayList<UUID>();
        for (var rev:db.revisions(owner,onlyReady)) {
            var hit=readyViews.get(new SchemaKey(owner,rev.id(),rev.version()));
            views.put(rev.id(),hit);
            if (hit==null) missing.add(rev.id());
        }
        if (!missing.isEmpty()) for (var row:db.accounts(owner,missing)) {
            var view=view(row);
            if (onlyReady && !"READY".equals(view.status())) continue;
            // OAuth warnings can change independently of the grant version.
            if ("READY".equals(view.status()) && !"OAUTH".equals(row.auth()) && view.error()==null && row.tools().length()<=262144)
                readyViews.put(new SchemaKey(owner,row.id(),row.version()),view);
            views.put(row.id(),view);
        }
        return views.values().stream().filter(Objects::nonNull).toList();
    }

    public Credential credential(Account a) {
        return switch(a.auth()) {
            case "TOKEN" -> Credential.bearer(vault.open(context(a.owner(),a.id()),a.secret()));
            case "OAUTH" -> Credential.bearer(oauth.token(a.owner(),a.secret()));
            case "API_KEY" -> {
                var bundle=catalog.bundle(a.serviceId());
                check(bundle!=null && catalog.require(a.serviceId()).endpoint().equals(a.endpoint()) && a.spec()==null);
                String app=bundle.id();
                String cipher=db.keyCipher(a.owner(),a.credentialId(),app).orElseThrow(Connections::missing);
                String value=vault.open(keyContext(a.owner(),app,a.credentialId()),cipher);
                yield new Credential(a.endpoint(),value,true,bundle.codeZero());
            }
            case "NONE" -> null;
            default -> throw missing();
        };
    }

    public String appScope(Account a) {
        var bundle=a.serviceId()==null?null:catalog.bundle(a.serviceId());
        if (bundle!=null) return "bundle/"+bundle.id();
        // Different OpenAPI contracts can share a gateway. Account labels and credentials never define an app.
        if (a.spec()!=null) return "OPENAPI/"+com.linkmind.Sha256.hex(a.endpoint()+"\n"+a.spec());
        return "MCP/"+com.linkmind.Sha256.hex(a.endpoint());
    }

    public static String accountScope(UUID id,UUID credential) {
        return "account/"+(credential==null?id:credential);
    }

    private JsonNode preferences(String owner) {
        return db.approval(owner).map(p->json.readTree(p.modes())).orElseGet(json::createObjectNode);
    }

    private static String mode(JsonNode modes,UUID id,UUID credential,String app) {
        return modes.path(accountScope(id,credential)).asString(modes.path(app).asString(modes.path("default").asString("LOW")));
    }

    public String reviewMode(Account a) {
        return mode(preferences(a.owner()),a.id(),a.credentialId(),appScope(a));
    }

    /** Only the signed quote adapter can open this separate application key. No SDK session is created. */
    public View connectQuotes(String owner,String account,Longbridge.QuoteKey credentials) {
        String secret=json.writeValueAsString(credentials);
        return tx.execute(status->{
            var key=UUID.randomUUID();
            db.createKey(owner,key,Longbridge.SERVICE,seal(owner,Longbridge.SERVICE,key,secret));
            var row=new Account(UUID.randomUUID(),owner,"Longbridge 只读报价",required(account,160),Longbridge.ENDPOINT,
                    "API_KEY",null,null,"DRAFT",1,"[]","[]","[]",null,true,key,Longbridge.SERVICE);
            db.create(row);
            return discover(row).connection();
        });
    }

    public Longbridge.QuoteKey quoteKey(Account row) {
        check(Longbridge.SERVICE.equals(row.serviceId()) && Longbridge.ENDPOINT.equals(row.endpoint())
                && row.credentialId()!=null && "READY".equals(row.status()) && "API_KEY".equals(row.auth()));
        String value=db.keyCipher(row.owner(),row.credentialId(),Longbridge.SERVICE).orElseThrow(Connections::missing);
        return json.readValue(vault.open(keyContext(row.owner(),Longbridge.SERVICE,row.credentialId()),value),Longbridge.QuoteKey.class);
    }

    private String keyContext(String owner,String app,UUID key) {
        return "api-key/"+owner+"/"+app+"/"+key;
    }

    private String seal(String owner,String app,UUID key,String value) {
        String token=required(value,8192);
        check(token.chars().allMatch(c->c>=33 && c<=126));
        return vault.seal(keyContext(owner,app,key),token);
    }

    /** Persist consent atomically. Never hold a database lock during remote discovery. */
    public List<View> connectServices(String owner,Batch batch) {
        var setup=batch.setup();
        check(setup!=null && setup.appId()!=null && "API_KEY".equals(setup.auth()) && setup.spec()==null);
        var bundle=catalog.bundle(setup.appId());
        check(bundle!=null && batch.services()!=null && !batch.services().isEmpty()
                && batch.services().size()<=bundle.services().size()
                && batch.services().contains(new Selection(setup.appId(),setup.endpoint())));
        var rows=tx.execute(status->{
            UUID key=UUID.randomUUID();
            String account=required(setup.account(),160);
            if (batch.reuse()==null) {
                db.createKey(owner,key,bundle.id(),seal(owner,bundle.id(),key,setup.token()));
            } else {
                var existing=db.account(owner,batch.reuse()).orElseThrow(Connections::missing);
                key=existing.credentialId();
                check(key!=null && db.lockKey(owner,key).orElseThrow(Connections::missing).equals(bundle.id()));
                existing=db.lock(owner,batch.reuse()).orElseThrow(Connections::missing);
                check(Objects.equals(existing.version(),batch.version()) && existing.account().equals(account)
                        && setup.token()==null);
            }
            var selected=new ArrayList<Account>();
            var ids=new HashSet<String>();
            if (batch.reuse()!=null) for (var sibling:db.siblings(owner,key)) ids.add(sibling.serviceId());
            for (var service:batch.services()) {
                check(service!=null && service.id()!=null && ids.add(service.id()) && bundle.equals(catalog.bundle(service.id())));
                var app=catalog.require(service.id());
                check(app.endpoint().equals(service.endpoint()));
                var row=new Account(UUID.randomUUID(),owner,app.name(),account,app.endpoint(),"API_KEY",null,
                        null,"DRAFT",1,"[]","[]","[]",null,true,key,app.id());
                db.create(row);
                selected.add(row);
            }
            return selected;
        });
        return discoverServices(rows);
    }

    // Only the selected, catalog-bound directory reads are independent. No tool is invoked here.
    private List<View> discoverServices(List<Account> rows) {
        try (var workers=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            return com.linkmind.agent.tool.AgentTool.Group.ordered(rows,workers,row->discover(row).connection());
        }
    }

    private Result changeKey(Account selected,String action,Change change) {
        var key=selected.credentialId();
        String owner=selected.owner();
        boolean rotate="authorize".equals(action);
        var active=tx.execute(status->{
            String app=db.lockKey(owner,key).orElseThrow(Connections::missing);
            var rows=db.siblings(owner,key);
            check(rows.stream().anyMatch(a->a.id().equals(selected.id()) && a.version()==change.version()));
            if (rotate && Longbridge.SERVICE.equals(app)) {
                try { json.readValue(change.token(),Longbridge.QuoteKey.class); }
                catch (RuntimeException invalid) { throw missing(); }
            }
            if (rotate) check(db.replaceKey(owner,key,seal(owner,app,key,change.token()))==1);
            var refresh=new ArrayList<Account>();
            for (var row:rows) {
                if (!rotate) {
                    if ("disconnectAll".equals(action) || row.id().equals(selected.id()))
                        save(row,"DISCONNECTED","[]","[]","[]",null,null,false);
                } else if ("PAUSED".equals(row.status())) {
                    save(row,"PAUSED","[]","[]","[]",null,null,false);
                } else {
                    refresh.add(save(row,"DRAFT","[]","[]","[]",null,null,Boolean.TRUE.equals(change.enableAll())));
                }
            }
            if (!rotate) db.deleteUnusedKey(owner,key);
            return refresh;
        });
        if (!rotate) return null;
        discoverServices(active);
        return new Result(view(db.account(owner,selected.id()).orElseThrow(Connections::missing)),null);
    }

    private String context(String owner,UUID id) { return "bearer/"+owner+"/"+id; }

    private String secret(String owner,UUID id,String auth,String token) {
        return switch(auth) {
            case "TOKEN" -> vault.seal(context(owner,id),required(token,8192));
            case "OAUTH" -> id+":"+UUID.randomUUID();
            case "NONE" -> null;
            default -> throw missing();
        };
    }

    public Result add(String owner,Setup input) {
        var app=input.appId()==null || input.appId().isBlank()?null:catalog.require(input.appId());
        if (app!=null) check(catalog.bundle(app.id())==null && app.endpoint().equals(input.endpoint()));
        String name=app==null?required(input.name(),120):app.name();
        String endpoint=http.endpoint(required(app==null?input.endpoint():app.endpoint(),2048)).toString();
        check(!FinancialEndpoints.restricted(endpoint));
        String spec=input.spec()==null || input.spec().isBlank()?null:required(input.spec(),524288);
        if (spec!=null) {
            check(app==null);
            transport.inspect(spec);
        }
        String auth=required(input.auth(),8);
        UUID id=UUID.randomUUID();
        // An explicitly requested automatic setup only probes the selected public MCP directory.
        // Never downgrade an existing login or send a token until the owner selects that method.
        List<Tool> publicTools=null;
        if ("AUTO".equals(auth)) {
            check(spec==null && input.token()==null);
            try {
                publicTools=transport.discover(endpoint,null,null);
                check(!publicTools.isEmpty());
                auth="NONE";
            } catch (ConnectorTransport.AuthRequired challenge) {
                auth="OAUTH";
            }
        }
        String reference=secret(owner,id,auth,input.token());
        // Only the server-created OAuth state can carry a consented continuation across the redirect.
        if ("OAUTH".equals(auth) && input.resume() && input.requestId()!=null) reference+=":"+input.requestId();
        var account=new Account(id,owner,name,required(input.account(),160),endpoint,auth,reference,
                spec,"DRAFT",1,"[]","[]","[]",null,true,null,null);
        String url=auth.equals("OAUTH") ? oauth.start(owner,endpoint,account.secret()) : null;
        db.create(account);
        if (publicTools!=null) return discovered(account,publicTools);
        return url==null ? discover(account) : new Result(view(account),url);
    }

    public Login complete(String owner,String state,String code,String issuer) {
        String ref=oauth.finish(owner,state,code,issuer);
        var parts=ref.split(":");
        var id=UUID.fromString(parts[0]);
        var a=db.account(owner,id).orElse(null);
        if (a==null || !a.status().equals("DRAFT") || !ref.equals(a.secret())) {
            oauth.revoke(owner,ref);
            throw missing();
        }
        return new Login(discover(a).connection(),parts.length==3?UUID.fromString(parts[2]):null);
    }

    record Probe(long version,String tool,JsonNode arguments) {}
    record ProbeResult(String status,String detail,JsonNode data) {}

    // A single owner-initiated GET for OpenAPI verification. No change to grants, chat or reusable result.
    ProbeResult probe(String owner,UUID id,Probe input) {
        var a=db.account(owner,id).orElseThrow(Connections::missing);
        check(a.version()==input.version() && Set.of("REVIEW","READY").contains(a.status()) && a.spec()!=null
                && !FinancialEndpoints.restricted(a.endpoint()));
        if ("READY".equals(a.status())) check(view(a).allowed().contains(input.tool()));
        var tool=view(a).tools().stream().filter(t->t.readOnly() && t.name().equals(input.tool()))
                .findFirst().orElseThrow(Connections::missing);
        transport.validate(tool,input.arguments());
        Runnable current=()->check(db.account(owner,id).filter(row->row.version()==a.version()
                && a.status().equals(row.status())).isPresent());
        try {
            JsonNode data=transport.call(a.endpoint(),credential(a),a.spec(),tool,input.arguments(),current);
            current.run();
            return new ProbeResult("RETURNED","服务有响应，请与已知记录逐项核对。",data);
        } catch (ConnectorOAuth.AuthorizationLost | ConnectorOAuth.TokenFailure failure) {
            return new ProbeResult("FAILED",failure.getMessage(),null);
        } catch (ConnectorTransport.AuthRequired denied) {
            return new ProbeResult("DENIED","服务拒绝访问，请核对账号与资源权限。",null);
        } catch (ConnectorTransport.NotFound absent) {
            return new ProbeResult("NOT_FOUND","服务返回 HTTP 404，请核对地址及记录标识。",null);
        } catch (RuntimeException unavailable) {
            return new ProbeResult("FAILED","未获得可核对的结果，请检查连接和接口说明。",null);
        }
    }

    public Result change(String owner,UUID id,String action,Change change) {
        var a=db.account(owner,id).orElseThrow(Connections::missing);
        check(change.version()==a.version());
        if (a.credentialId()!=null && Set.of("authorize","disconnect","disconnectAll").contains(action))
            return changeKey(a,action,change);
        switch(action) {
            case "activate" -> {
                check(Set.of("REVIEW","PAUSED","READY").contains(a.status()));
                var allowed=names(change.allowed());
                var automatic=names(change.automatic());
                var current=view(a);
                if ("INVALID".equals(current.status())) throw new IllegalArgumentException(current.error());
                var tools=current.tools();
                check(!allowed.isEmpty() && allowed.containsAll(automatic));
                check(tools.stream().map(Tool::name).toList().containsAll(allowed));
                check(tools.stream().filter(t -> t.readOnly() && !t.destructive()).map(Tool::name).toList().containsAll(automatic));
                if ("READY".equals(a.status()) && allowed.equals(current.allowed()) && automatic.equals(current.automatic()))
                    return new Result(view(a),null);
                var saved=save(a,"READY",a.tools(),json.writeValueAsString(allowed),json.writeValueAsString(automatic),a.secret(),null);
                return new Result(view(saved),null);
            }
            case "refresh" -> {
                check(!a.status().equals("DRAFT") || a.credentialId()!=null);
                return discover(a);
            }
            case "pause" -> {
                check(a.status().equals("READY"));
                return new Result(view(save(a,"PAUSED",a.tools(),a.allowed(),a.automatic(),a.secret(),null)),null);
            }
            case "authorize","disconnect" -> {
                boolean remove=action.equals("disconnect");
                check(remove || !a.auth().equals("NONE"));
                String ref=remove?null:secret(owner,id,a.auth(),change.token());
                // Complete discovery before retiring a working grant. Unclaimed attempts expire in ten minutes.
                String url=!remove && a.auth().equals("OAUTH") ? oauth.start(owner,a.endpoint(),ref) : null;
                // Only an explicit new consent can turn automatic discovery back on.
                var next=save(a,remove?"DISCONNECTED":"DRAFT","[]","[]","[]",ref,null,
                        !remove && Boolean.TRUE.equals(change.enableAll()));
                if (a.auth().equals("OAUTH")) oauth.revoke(owner,a.secret());
                if (remove) return null;
                return url==null ? discover(next) : new Result(view(next),url);
            }
            default -> throw missing();
        }
    }

    private List<String> names(List<String> values) {
        return values==null?List.of():values.stream().map(v->required(v,512)).distinct().sorted().toList();
    }

    private Result discover(Account a) {
        List<Tool> found;
        try {
            if (Longbridge.SERVICE.equals(a.serviceId())) {
                check(Longbridge.ENDPOINT.equals(a.endpoint()) && "API_KEY".equals(a.auth()));
                found=List.of(new Tool("quote","港美只读报价。须逐市场核验数据用途。",json.createObjectNode().put("type","object"),true));
            } else {
                check(!FinancialEndpoints.restricted(a.endpoint()) || "API_KEY".equals(a.auth()) && catalog.bundle(a.serviceId())!=null);
                found=transport.discover(a.endpoint(),credential(a),a.spec());
            }
            check(!found.isEmpty() && found.stream().map(Tool::name).distinct().count()==found.size());
        } catch (ConnectorOAuth.AuthorizationLost lost) {
            return invalidate(a,lost.getMessage());
        } catch (ConnectorOAuth.TokenFailure temporary) {
            if (!"DRAFT".equals(a.status())) throw temporary;
            return invalidate(a,temporary.getMessage());
        } catch (ConnectorTransport.AuthRequired auth) {
            return invalidate(a,"服务拒绝访问，请核对账号或重新授权");
        } catch (RuntimeException failure) {
            return invalidate(a,"未能确认工具清单，请检查地址、凭据和服务支持范围后刷新");
        }
        return discovered(a,found);
    }

    private Result discovered(Account a,List<Tool> found) {
        String tools=json.writeValueAsString(found);
        if (a.initialDiscovery()) {
            var allowed=found.stream().map(Tool::name).sorted().toList();
            var automatic=found.stream().filter(t -> t.readOnly() && !t.destructive()).map(Tool::name).sorted().toList();
            return new Result(view(save(a,"READY",tools,json.writeValueAsString(allowed),
                    json.writeValueAsString(automatic),a.secret(),null)),null);
        }
        // A provider can reorder its pages. Keep the old order and version because tool keys contain indexes.
        if ("READY".equals(a.status()) && (tools.equals(a.tools()) || new HashSet<>(found).equals(new HashSet<>(definitions(a))))) {
            var current=db.account(a.owner(),a.id()).orElseThrow(Connections::missing);
            check(current.version()==a.version());
            return new Result(view(current),null);
        }
        return new Result(view(save(a,"REVIEW",tools,"[]","[]",a.secret(),null)),null);
    }

    public Result invalidate(Account a,String error) {
        return new Result(view(save(a,"INVALID","[]","[]","[]",a.secret(),error)),null);
    }

    private Account save(Account a,String status,String tools,String allowed,String automatic,String secret,String error) {
        return save(a,status,tools,allowed,automatic,secret,error,a.initialDiscovery() && "INVALID".equals(status));
    }

    private Account save(Account a,String status,String tools,String allowed,String automatic,String secret,String error,
                         boolean initialDiscovery) {
        return tx.execute(s -> {
            var next=new Account(a.id(),a.owner(),a.name(),a.account(),a.endpoint(),a.auth(),secret,
                    a.spec(),status,a.version(),tools,allowed,automatic,error,
                    initialDiscovery,"DISCONNECTED".equals(status)?null:a.credentialId(),a.serviceId());
            check(db.change(next)==1);
            db.retire(a.id());
            return db.lock(a.owner(),a.id()).orElse(next);
        });
    }

    public static String key(View account,int index) {
        return account.id()+":"+account.version()+":"+index;
    }

    // An account-qualified name selects a schema only. Calls require its numeric, versioned key.
    public static String descriptor(View account,Tool tool) {
        return account.id()+":"+account.version()+":@"+tool.name();
    }

    public Target describe(String owner,String id) {
        if (!id.contains(":@")) return resolve(owner,id,false);
        var row=db.account(owner,UUID.fromString(required(id,256).split(":",2)[0])).orElseThrow(Connections::missing);
        var a=grant(row,row.error());
        for (int i=0;i<a.tools().size();i++)
            if (descriptor(a,a.tools().get(i)).equals(id)) return target(row,a,i);
        throw missing();
    }

    // Ported from OpenClaw findToolSearchCatalogEntry. A bare name is never an authority.
    public Target resolve(String owner,String id,boolean lock) {
        String[] parts=required(id,100).split(":",-1);
        check(parts.length==3);
        UUID connection=UUID.fromString(parts[0]);
        Account row=(lock?db.lock(owner,connection):db.account(owner,connection)).orElseThrow(Connections::missing);
        var a=grant(row,row.error());
        int index=Integer.parseInt(parts[2]);
        check(key(a,index).equals(id));
        return target(row,a,index);
    }

    private Target target(Account row,View a,int index) {
        check(!FinancialEndpoints.restricted(a.endpoint()));
        check("READY".equals(a.status()) && index>=0 && index<a.tools().size());
        Tool tool=a.tools().get(index);
        check(a.allowed().contains(tool.name()));
        return new Target(row,tool,key(a,index),a.automatic().contains(tool.name()) && tool.readOnly());
    }
}
