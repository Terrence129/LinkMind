package com.linkmind.connector;

import com.linkmind.connector.catalog.AppCatalog;
import com.linkmind.connector.oauth.ConnectorOAuth;
import com.linkmind.connector.execution.ConnectorActions;
import com.linkmind.account.AccountAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import java.util.*;
import static com.linkmind.connector.Connections.*;

@RestController
@RequestMapping("/api/connectors")
public record ConnectorController(AccountAccess access, ConnectorMapper db,
                                  Connections connections, ConnectorActions actions, AppCatalog catalog, ConnectorOAuth oauth,
                                  TransactionTemplate tx) {
    @PostMapping("/delivery-preference")
    ConnectorMapper.Preference preference(HttpServletRequest req,@RequestBody ConnectorMapper.Preference input) {
        String user=access.requireWorkspace(req);
        String email=input.email()==null ? null : input.email().strip();
        if (email==null || email.length()>254 || (!email.isEmpty() &&
                !email.matches("[^@\\s,;<>\\p{Cntrl}]+@[^@\\s,;<>\\p{Cntrl}]+")))
            throw new org.springframework.web.server.ResponseStatusException(HttpStatus.BAD_REQUEST,"请填写一个收件地址");
        if (db.savePreference(user,email,input.revision())!=1)
            throw new org.springframework.web.server.ResponseStatusException(HttpStatus.CONFLICT,"收件地址已更新，请刷新");
        return db.preference(user).orElseThrow();
    }

    record ApprovalChange(UUID revision, String scope, String mode, UUID connectionId, Long version) {}

    @PostMapping("/approval")
    Map<String,?> approval(HttpServletRequest req,@RequestBody ApprovalChange choice) {
        String owner=access.requireWorkspace(req);
        check(choice.scope()!=null && ("default".equals(choice.scope()) || choice.connectionId()!=null));
        check(choice.mode()==null || Set.of("ASK","READ","LOW").contains(choice.mode()));
        tx.executeWithoutResult(status->{
            String scope="default";
            if (!scope.equals(choice.scope())) {
                var row=db.lock(owner,choice.connectionId()).orElseThrow(Connections::missing);
                check(Objects.equals(row.version(),choice.version()));
                scope=switch (choice.scope()) {
                    case "account" -> accountScope(row.id(),row.credentialId());
                    case "app" -> connections.appScope(row);
                    default -> throw missing();
                };
            }
            if (db.setApproval(owner,scope,choice.mode(),choice.revision())!=1)
                throw new org.springframework.web.server.ResponseStatusException(HttpStatus.CONFLICT,"确认设置已更新，请刷新");
        });
        return Map.of();
    }

    @GetMapping("/catalog")
    AppCatalog.Results catalog(HttpServletRequest req,@RequestParam(defaultValue="") String query,
                               @RequestParam(defaultValue="false") boolean remote) {
        access.requireWorkspace(req);
        return catalog.search(query,remote);
    }

    @PostMapping("/connect-services")
    List<View> connectServices(HttpServletRequest req,@RequestBody Batch batch) {
        String user=access.requireWorkspace(req);
        check(batch.setup()!=null);
        actions.checkSetup(user,batch.setup());
        var rows=connections.connectServices(user,batch);
        var setup=batch.setup();
        if (setup.resume()) rows.stream().filter(a->a.serviceId().equals(setup.appId())).findFirst()
                .ifPresent(a->resume(user,setup.requestId(),a));
        return rows;
    }

    @GetMapping({"","/activity"})
    Map<String,?> list(HttpServletRequest req) {
        String user=access.requireWorkspace(req);
        boolean activity=req.getRequestURI().endsWith("/activity");
        var rows=activity?List.<View>of():connections.list(user);
        return Map.of("approval",activity?Map.of():db.approval(user).orElse(new ConnectorMapper.Approval("{}",null)),
                "presetAuth",activity?Map.of():catalog.presetAuth(),
                "bundles",activity?List.of():catalog.bundles(),
                "connections",activity ? db.identities(user) : rows,
                "missingOAuthClients",activity ? Set.of() : oauth.missingClients(catalog.requiredClients()),
                "delivery",activity ? Map.of() : db.preference(user).orElse(new ConnectorMapper.Preference("",null)),
                "requests",actions.requests(user,null),
                "history",db.history(user).stream().map(actions::log).toList(),
                "watches",db.watches(user).stream().map(actions::log).toList());
    }

    @GetMapping("/requests")
    List<ConnectorActions.Request> requests(HttpServletRequest req,@RequestParam(required=false) UUID conversationId) {
        return actions.requests(access.requireWorkspace(req),conversationId);
    }

    @GetMapping("/receipts")
    List<UUID> receipts(HttpServletRequest req,@RequestParam UUID conversationId) {
        return db.receipts(access.requireWorkspace(req),conversationId);
    }

    @PostMapping("/connect")
    Result add(HttpServletRequest req,@RequestBody Setup setup) {
        String user=access.requireWorkspace(req);
        actions.checkSetup(user,setup);
        var result=connections.add(user,setup);
        if (setup.resume()) resume(user,setup.requestId(),result.connection());
        return result;
    }

    private void resume(String owner,UUID request,View connection) {
        if (request==null || !"READY".equals(connection.status())) return;
        try {
            // Reuse the same version, owner, target and current-instruction checks as manual selection.
            actions.decide(owner,request,"use",connection.id(),connection.version(),null,false,false);
        } catch (IllegalArgumentException stale) {
            // A cancelled or superseded task cannot invalidate an independently completed login.
        }
    }

    @PostMapping("/{id}/probe")
    ProbeResult probe(HttpServletRequest req,@PathVariable UUID id,@RequestBody Probe input) {
        return connections.probe(access.requireWorkspace(req),id,input);
    }

    @PostMapping("/{id}/{action}")
    Object change(HttpServletRequest req,@PathVariable UUID id,@PathVariable String action,@RequestBody Change change) {
        String user=access.requireWorkspace(req);
        if ("activate".equals(action) && change.requestId()!=null) {
            return tx.execute(status->{
                actions.lockSetup(user,change.requestId());
                var result=connections.change(user,id,action,change);
                actions.decide(user,change.requestId(),"use",id,result.connection().version(),null,false,false);
                return result;
            });
        }
        var result=connections.change(user,id,action,change);
        return result==null?Map.of():result;
    }

    record Decision(UUID connectionId,Long version,String confirmationId,Boolean followPages,Boolean gmailHistory) {}

    @PostMapping("/requests/{id}/{action}")
    Map<String,?> decide(HttpServletRequest req,@PathVariable UUID id,@PathVariable String action,@RequestBody Decision body) {
        var confirmation=actions.decide(access.requireWorkspace(req),id,action,body.connectionId(),body.version(),body.confirmationId(),Boolean.TRUE.equals(body.followPages()),Boolean.TRUE.equals(body.gmailHistory()));
        return confirmation==null ? Map.of() : Map.of("confirmation",confirmation);
    }

    @PostMapping("/watches/{id}/stop")
    Map<String,?> stop(HttpServletRequest req,@PathVariable UUID id) {
        String user=access.requireWorkspace(req);
        tx.executeWithoutResult(s->{
            var op=db.lockOperation(user,id).filter(o->"WATCH".equals(o.kind())).orElseThrow(Connections::missing);
            if (Set.of("ACTIVE","RETRYING").contains(op.state()))
                db.transition(id,op.state(),"STOPPED","本人已停止关注",null,false);
        });
        return Map.of();
    }

    // The browser returns from a different origin. Keep SameSite=Strict and redeem in a same-origin POST.
    @GetMapping(value="/oauth/callback",produces="text/html;charset=UTF-8")
    ResponseEntity<String> callback() {
        var nonce=UUID.randomUUID().toString();
        return ResponseEntity.ok().header("Referrer-Policy","no-referrer")
                .header("Content-Security-Policy","default-src 'none'; script-src 'nonce-"+nonce+"'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'")
                .body("""
                    <!doctype html><html lang="zh-CN"><meta charset="utf-8"><title>应用连接 · LinkMind</title>
                    <meta name="viewport" content="width=device-width, initial-scale=1">
                    <p role="status">正在核对授权结果…</p>
                    <script nonce="%s">
                    const q=new URLSearchParams(location.search);
                    history.replaceState(null,'',location.pathname);
                    const statusText=document.querySelector('p');
                    fetch(location.pathname,{method:'POST',headers:{'Content-Type':'application/json'},
                      body:JSON.stringify({state:q.get('state'),code:q.get('code'),issuer:q.get('iss')})})
                      .then(r=>{if(!r.ok) throw Error();statusText.textContent='已收到授权，可返回 LinkMind 查看连接状态。';window.close()})
                      .catch(()=>{statusText.textContent='未完成授权或登录已过期。请返回 LinkMind 检查连接。'});
                    </script></html>
                    """.formatted(nonce));
    }

    record Grant(String state,String code,String issuer) {}
    @PostMapping("/oauth/callback")
    Map<String,?> authorize(HttpServletRequest req,@RequestBody Grant grant) {
        String owner=access.requireWorkspace(req);
        var login=connections.complete(owner,grant.state(),grant.code(),grant.issuer());
        resume(owner,login.requestId(),login.connection());
        return Map.of();
    }

    @ExceptionHandler(ConnectorOAuth.SetupFailure.class)
    ResponseEntity<Map<String,String>> setupFailure(ConnectorOAuth.SetupFailure error) {
        return ResponseEntity.badRequest().body(Map.of("message",error.getMessage()));
    }

    @ExceptionHandler({IllegalArgumentException.class,tools.jackson.core.JacksonException.class,IllegalStateException.class})
    ResponseEntity<Map<String,String>> denied(RuntimeException error) {
        // Never forward exceptions carrying a URL, credential, provider response, or raw schema.
        return ResponseEntity.badRequest().body(Map.of("message","无法确认连接或授权。请刷新并核对目标、服务地址、凭据和工具定义。"));
    }
}
