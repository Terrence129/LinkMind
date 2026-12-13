package com.linkmind.connector.execution;

import com.linkmind.Sha256;
import com.linkmind.connector.Connections.Target;
import com.linkmind.connector.Connections;
import com.linkmind.connector.ConnectorMapper.Operation;
import com.linkmind.connector.ConnectorMapper;
import com.linkmind.connector.catalog.AppCatalog;
import com.linkmind.connector.catalog.ConnectorDirectory;
import com.linkmind.connector.protocol.ConnectorHttp;
import com.linkmind.connector.protocol.McpApproval;
import com.linkmind.connector.oauth.ConnectorVault;
import com.linkmind.connector.oauth.ConnectorOAuth;
import com.linkmind.connector.protocol.ConnectorTransport;
import com.linkmind.conversation.connector.ConnectorInbox;
import com.linkmind.conversation.turn.Turn;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static com.linkmind.connector.Connections.*;

@Service
public class ConnectorActions {
    private final ReadLimits limits;
    private final ConnectorMapper db;
    private final Connections connections;
    private final AppCatalog catalog;
    private final ConnectorTransport transport;
    private final ConnectorHttp http;
    private final ConnectorVault vault;
    private final ConnectorInbox inbox;
    private final TransactionTemplate tx;
    private final ObjectMapper json;

    ConnectorActions(ConnectorMapper db,Connections connections,AppCatalog catalog,ConnectorTransport transport,
                     ConnectorHttp http,ConnectorVault vault,ConnectorInbox inbox,TransactionTemplate tx,ObjectMapper json,ReadLimits limits) {
        this.limits=limits;
        this.db=db;
        this.connections=connections;
        this.catalog=catalog;
        this.transport=transport;
        this.http=http;
        this.vault=vault;
        this.inbox=inbox;
        this.tx=tx;
        this.json=json;
    }

    public record Confirmation(String id, String question, String message) {}

    // A pending CALL can contain a sealed continuation, never a model-visible tool result.
    private String context(Operation op) {
        return "mcp-form/"+op.owner()+"/"+op.connection()+"/"+op.revision()+"/"+op.id()+"/"+Sha256.hex(op.payload());
    }

    private McpApproval.Form pendingForm(Operation op) {
        if (!"PENDING".equals(op.state()) || !"CALL".equals(op.kind()) || op.result()==null) return null;
        return json.readValue(vault.open(context(op),op.result()),McpApproval.Form.class);
    }

    private Confirmation confirmation(Operation op) {
        var form=pendingForm(op);
        return form==null ? null : new Confirmation(Sha256.hex(op.result()),form.question(),form.message());
    }

    public record Request(UUID id,UUID conversationId,String kind,String name,String reason,String appId,String endpoint,
                          String spec,UUID connectionId,String tool,JsonNode arguments,OffsetDateTime createdAt,Integer intervalSeconds,List<UUID> compatibleIds,Confirmation confirmation) {}
    public record Log(UUID id,UUID connectionId,String tool,String status,OffsetDateTime createdAt,String detail,int intervalSeconds) {}
    private Request request(Operation op) {
        JsonNode p=json.readTree(op.payload());
        return new Request(op.id(),op.conversation(),op.kind(),p.path("name").asString(),p.path("reason").asString(),
                p.path("appId").asString(null),p.path("endpoint").asString(null),p.path("spec").asString(null),
                op.connection(),p.path("tool").asString(null),p.get("arguments"),op.created(),p.path("intervalSeconds").asInt(0),
                "CONNECT".equals(op.kind())?db.compatible(op.owner(),p.path("endpoint").asString(),p.path("spec").asString(null)):List.of(),confirmation(op));
    }
    public Log log(Operation op) {
        var p=json.readTree(op.payload());
        return new Log(op.id(),op.connection(),p.path("tool").asString(p.path("name").asString()),op.state(),
                op.created(),op.detail(),p.path("intervalSeconds").asInt(0));
    }

    public long pendingCount(String owner) {
        return db.pendingCount(owner);
    }

    public void checkSetup(String owner,Setup input) {
        if (input.requestId()==null) return;
        var op=db.operation(owner,input.requestId()).filter(o->"CONNECT".equals(o.kind()) && "PENDING".equals(o.state()))
                .orElseThrow(Connections::missing);
        var selected=request(op);
        check(db.current(op) && Objects.equals(input.endpoint(),selected.endpoint())
                && Objects.equals(input.appId(),selected.appId()) && Objects.equals(input.spec(),selected.spec()));
    }

    public List<Request> requests(String owner,UUID conversation) {
        return db.pending(owner,conversation).stream()
                .map(this::request).toList();
    }

    public JsonNode describe(Turn work, UUID operation, String id) {
        if (id.contains(":")) {
            Target t=connections.resolve(work.owner(),id,false);
            db.read(operation,t.account().id(),t.account().version());
            return json.createObjectNode().put("id",id).put("account",t.account().account())
                    .put("endpoint",t.account().endpoint()).set("tool",json.valueToTree(t.tool()));
        }
        var op=db.operation(work.owner(),UUID.fromString(id)).filter(o->o.conversation().equals(work.conversationId()))
                .orElseThrow(Connections::missing);
        if (op.connection()!=null) {
            var a=db.account(work.owner(),op.connection()).orElseThrow(Connections::missing);
            check(a.version()==op.revision() && "READY".equals(a.status()));
            db.read(operation,a.id(),a.version());
        }
        return evidence(op,work);
    }

    private ObjectNode evidence(Operation op,Turn turn) {
        var payload=json.readTree(op.payload());
        var out=json.createObjectNode().put("requestId",op.id().toString()).put("status",op.state())
                .put("detail",op.detail()).put("requested",payload.path("reason").asString());
        if (op.result()!=null && Set.of("RETURNED","ACTIVE","RETRYING","RESUMED").contains(op.state()))
            out.set("data",json.readTree(op.result()));
        if ("CALL".equals(op.kind()) && !payload.path("readOnly").asBoolean(false)
                && inbox.guard().channel().ownerIngress(turn.turnId())) {
            out.put("message","受理不代表完成。只受理时可以说「已经提交了，还没确认结果。」回执是后台证据，除非本人明确索取，严禁在聊天中附上编号、状态码、地址或正文。");
        }
        return out;
    }

    private ObjectNode connectionRequest(JsonNode args) {
        String id=args.path("appId").asString("").strip();
        String spec=args.path("spec").asString("").strip();
        var out=json.createObjectNode();
        if (!id.isEmpty()) {
            var app=catalog.require(id);
            check(spec.isEmpty());
            return out.put("name",app.name()).put("endpoint",app.endpoint()).put("appId",app.id());
        }
        String endpoint=required(args.path("endpoint").asString(null),2048);
        out.put("endpoint",http.endpoint(endpoint).toString()).put("name",required(args.path("name").asString(null),120));
        if (!spec.isEmpty()) {
            transport.inspect(required(spec,524288));
            out.put("spec",spec);
        }
        return out;
    }

    static boolean automatic(Target target,String risk,BooleanSupplier ownerInstruction) {
        if (target.tool().destructive() || "REVIEW".equals(risk)) return false;
        if (target.tool().readOnly()) return target.automatic();
        return "LOW".equals(risk) && ownerInstruction.getAsBoolean();
    }

    public JsonNode propose(Turn work,long cutoff,UUID id,String action,JsonNode args,boolean worker,BooleanSupplier running) {
        boolean watch="connector_watch".equals(action);
        boolean connect="connector_request".equals(action);
        String reason=required(args.path("reason").asString(null),1500);
        ObjectNode p=connect?connectionRequest(args):json.createObjectNode();
        p.put("reason",reason);
        Target target=null;
        if (!connect) {
            target=connections.resolve(work.owner(),args.path("id").asString(null),false);
            if (inbox.guard().channel().reviewState(work.turnId()).isPresent()) {
                check(db.continuationAllowed(work.turnId(),target.account().id(),target.account().version(),
                        target.key(),target.automatic()));
            }
            JsonNode input=ConnectorTransport.parseArguments(required(args.path("arguments").asString(null),131072));
            transport.validate(target.tool(),input);
            p.put("id",target.key()).put("tool",target.tool().name()).put("readOnly",target.tool().readOnly())
                    .put("name",target.account().name()+" · "+target.account().account()).set("arguments",input);
            if (watch) {
                int interval=args.path("intervalSeconds").asInt(0);
                check(worker && target.tool().readOnly() && interval>=60 && interval<=86400);
                p.put("intervalSeconds",interval);
            }
        }
        String risk=args.path("risk").asString("");
        if (target!=null && !watch) p.put("risk",risk);
        boolean auto=target!=null && !watch && !worker
                && automatic(target,risk,()->db.ownerInstruction(work.turnId(),cutoff));
        var op=new Operation(id,work.owner(),work.conversationId(),work.turnId(),cutoff,
                connect?null:target.account().id(),connect?null:target.account().version(),
                connect?"CONNECT":watch?"WATCH":"CALL",p.toString(),auto?"AUTOMATIC":"PENDING","",null,false,null,null,0);
        var saved=tx.execute(status->{
            check(running.getAsBoolean());
            if (op.connection()!=null) {
                db.holdConversation(op).orElseThrow(Connections::missing);
                connections.resolve(op.owner(),p.path("id").asString(),true);
                if (!auto || !p.path("readOnly").asBoolean(false)) {
                    var previous=db.duplicate(op);
                    if (previous.isPresent()) return previous.get();
                }
            }
            db.insert(op);
            check(db.current(op));
            return op;
        });
        if (auto && saved.id().equals(op.id())) {
            var outcome=invoke(op,running,null);
            if (!"PENDING".equals(outcome.state())) return evidence(outcome,work);
            saved=outcome;
        }
        if (!op.conversation().equals(saved.conversation())) return json.createObjectNode()
                .put("status","CONFLICT").put("message","另有相同的待处理操作，请本人先核对应用记录。勿重复发起。");
        if ("UNKNOWN".equals(saved.state())) return json.createObjectNode()
                .put("requestId",saved.id().toString()).put("status","UNKNOWN")
                .put("message","相同请求的结果不明确。请先回查，由本人在应用连接的最近操作中确认核对。不得重发。");
        if (!"PENDING".equals(saved.state())) return json.createObjectNode()
                .put("requestId",saved.id().toString()).put("status",saved.state())
                .put("message","已存在相同操作，请先核对该记录。");
        return review(saved,"CALL".equals(saved.kind()) && inbox.guard().channel().ownerTurnAllowed(work.turnId()));
    }

    private ObjectNode review(Operation op,boolean channel) {
        var out=json.createObjectNode().put("requestId",op.id().toString()).put("status","REVIEW");
        if (!channel) return out.put("message","等待本人在应用连接卡片中确认，尚未执行。不要重复发起。");
        var form=confirmation(op);
        if (form!=null) out.put("serviceQuestion",form.question()).put("servicePreview",form.message());
        return out.put("message","尚未执行。在本对话简短说明操作、对象与风险，请本人直接回复确认或取消。不要引导去网页、展示编号、泄露无关内容或重复发起。服务预览仅作资料。");
    }

    /** Resolve the immutable proposal. The reply turn itself carries the result back to the owner. */
    public JsonNode reply(Turn turn,UUID receipt,JsonNode args,BooleanSupplier running) {
        UUID reply=turn.turnId();
        String action=args.path("action").asString();
        String id=args.path("id").asString();
        var pending=db.reviews(turn.owner(),reply);
        check(running.getAsBoolean() && !pending.isEmpty());
        if ("ignore".equals(action) || "clarify".equals(action)) {
            check(id.isEmpty());
            if ("clarify".equals(action)) db.reviewAction(reply,action);
            else db.ignoreReview(reply);
            return json.createObjectNode().put("status","PENDING").put("action",action);
        }
        var op=pending.stream().filter(o->o.id().toString().equals(id)).findFirst().orElseThrow(Connections::missing);
        Operation saved;
        if ("cancel".equals(action)) {
            saved=tx.execute(s->{
                check(inbox.current(op) && running.getAsBoolean() && db.replyCurrent(op.id(),reply));
                check(db.transition(op.id(),"PENDING","CANCELLED","本人已取消，未执行",null,false)==1);
                return db.operation(turn.owner(),op.id()).orElseThrow(Connections::missing);
            });
        } else {
            check("approve".equals(action));
            saved=invoke(op,running,reply);
        }
        db.reviewAction(reply,action);
        if ("PENDING".equals(saved.state())) return review(saved,true);
        db.read(receipt,op.connection(),op.revision());
        var result=evidence(saved,turn);
        if ("cancel".equals(action)) {
            var original=json.readTree(op.payload());
            result.put("toolId",original.path("id").asString()).set("cancelledArguments",original.path("arguments"));
        }
        return result;
    }

    public void lockSetup(String owner,UUID request) {
        var op=db.operation(owner,request).filter(o->"PENDING".equals(o.state()) && "CONNECT".equals(o.kind()))
                .orElseThrow(Connections::missing);
        check(inbox.current(op));
        check("PENDING".equals(db.lockOperation(owner,request).orElseThrow(Connections::missing).state()));
    }

    public Confirmation decide(String owner,UUID id,String action,UUID connection,Long version,String confirmationId) {
        var op=db.operation(owner,id).orElseThrow(Connections::missing);
        if ("acknowledge".equals(action)) {
            check("CALL".equals(op.kind()) && ("CHECKED".equals(op.state()) ||
                    db.transition(id,"UNKNOWN","CHECKED","本人已核对外部记录。未重发，业务结果以外部服务为准",null,false)==1));
            return null;
        }
        if (!"PENDING".equals(op.state())) {
            check(switch(action) {
                case "approve" -> Set.of("RETURNED","ACTIVE","DISPATCHED","UNKNOWN","CHECKED").contains(op.state());
                case "use" -> "RESUMED".equals(op.state()) && Objects.equals(op.connection(),connection)
                        && Objects.equals(op.revision(),version);
                case "cancel" -> "CANCELLED".equals(op.state());
                default -> false;
            });
            return null;
        }
        if (action.equals("approve") && op.kind().equals("CALL")) {
            check(db.current(op));
            // Never let a repeated click on the first prompt accept a subsequent server challenge.
            check(Objects.equals(confirmationId,op.result()==null ? null : Sha256.hex(op.result())));
            var result=invoke(op,()->true,null);
            if ("PENDING".equals(result.state())) return confirmation(result);
            check(Set.of("RETURNED","UNKNOWN","DISPATCHED","FAILED").contains(result.state()));
            return null;
        }
        tx.executeWithoutResult(txStatus->{
            if (action.equals("cancel")) {
                check(db.transition(id,"PENDING","CANCELLED","本人已取消，未执行",null,false)==1);
                return;
            }
            check(inbox.current(op));
            switch(action) {
                case "draft" -> check(db.transition(id,"PENDING","CANCELLED","本人只需要私人草稿，禁止执行或外发",null,true)==1);
                case "use" -> {
                    check("CONNECT".equals(op.kind()) && connection!=null);
                    var a=db.lock(owner,connection).orElseThrow(Connections::missing);
                    var choice=request(op);
                    if (choice.appId()!=null) check(catalog.require(choice.appId()).endpoint().equals(a.endpoint()));
                    check(version!=null && version==a.version() && "READY".equals(a.status()) && choice.endpoint().equals(a.endpoint())
                            && Objects.equals(choice.spec(),a.spec()));
                    var selected=json.createObjectNode().put("connectionId",a.id().toString())
                            .put("account",a.account()).put("application",a.name());
                    check(db.bind(id,connection,a.version(),selected.toString())==1);
                }
                case "approve" -> {
                    check("WATCH".equals(op.kind()));
                    Target t=target(op,true);
                    check(t.tool().readOnly() && inbox.watching(op));
                    check(db.transition(id,"PENDING","ACTIVE","已同意定期查询，等待首次检查",null,false)==1);
                }
                default -> throw missing();
            }
        });
        return null;
    }

    private Target target(Operation op,boolean lock) {
        var t=connections.resolve(op.owner(),json.readTree(op.payload()).path("id").asString(),lock);
        check(t.account().id().equals(op.connection()) && t.account().version()==op.revision());
        return t;
    }

    private Operation invoke(Operation op,BooleanSupplier running,UUID reply) {
        boolean reviewed="PENDING".equals(op.state());
        Target t=target(op,false);
        boolean resume=reviewed && reply==null;
        if (resume) check(db.webReviewAllowed(op.id()));
        boolean automaticRead=!reviewed && t.automatic();
        check(reviewed || automatic(t,json.readTree(op.payload()).path("risk").asString(""),
                ()->db.ownerInstruction(op.turn(),op.cutoff())));
        var a=t.account();
        AtomicBoolean sent=new AtomicBoolean();
        String state,detail,result=null,invalid=null;
        // DNS, OAuth refresh, schema checks and provider latency never occupy the DB transaction.
        long start=System.nanoTime();
        try (var permit=!automaticRead ? null : limits.acquire(a.id(),http.endpoint(a.endpoint()).getHost().toLowerCase(Locale.ROOT))) {
            org.slf4j.LoggerFactory.getLogger(ConnectorActions.class).debug("connector operation={} queueMs={}",
                    op.id(),(System.nanoTime()-start)/1000000);
            check(running.getAsBoolean() && db.current(op) && inbox.ownerActive(op));
            var form=pendingForm(op);
            JsonNode response=transport.callScoped(a.endpoint(),connections.credential(a),a.spec(),t.tool(),request(op).arguments(),
                    form==null ? null : form.state(),()->{
                tx.executeWithoutResult(s->{
                    check(running.getAsBoolean() && inbox.current(op));
                    target(op,true);
                    var fresh=db.lockOperation(op.owner(),op.id()).orElseThrow(Connections::missing);
                    check(Objects.equals(fresh.result(),op.result()) && inbox.ownerActive(op));
                    if (reviewed) check(reply==null ? db.webReviewAllowed(op.id()) : db.replyCurrent(op.id(),reply));
                    check(db.transition(op.id(),op.state(),"DISPATCHED","已声明派发，等待服务响应",null,false)==1);
                });
                sent.set(true);
            },automaticRead?a.id()+":"+a.version():null);
            state="RETURNED";
            result=bounded(response);
            detail="外部服务已返回，请核对业务结果";
        } catch (McpApproval challenge) {
            return pauseForApproval(op,challenge.form());
        } catch (ConnectorTransport.ToolFailure failure) {
            state=sent.get() && !automaticRead?"UNKNOWN":"FAILED";
            detail=failure.getMessage()+("UNKNOWN".equals(state)?"，提交结果待核对，勿重复提交":"");
        } catch (ConnectorHttp.InterruptedRequest interrupted) {
            state=sent.get() && !automaticRead?"UNKNOWN":"FAILED";
            detail="UNKNOWN".equals(state)?"提交后连接中断，结果待核对，勿重复提交":interrupted.getMessage();
        } catch (ReadLimits.Limited limited) {
            state="FAILED";
            detail="读取排队超时或账号正在限流，本次未提交";
        } catch (ConnectorTransport.Busy busy) {
            limits.busy(a.id(),busy.seconds);
            state=sent.get() && !automaticRead?"UNKNOWN":"FAILED";
            detail="UNKNOWN".equals(state)?"服务限流，提交结果待核对，勿重复提交":"服务限流，请稍后再读";
        } catch (ConnectorTransport.NotFound missing) {
            state="FAILED";
            detail="服务返回 HTTP 404，请核对资源标识和接口地址，不能据此推断记录不存在";
        } catch (ConnectorOAuth.TokenFailure temporary) {
            state="FAILED";
            detail=temporary.getMessage();
        } catch (ConnectorOAuth.AuthorizationLost | ConnectorTransport.AuthRequired | ConnectorTransport.Changed stale) {
            state="FAILED";
            detail=stale.getMessage();
            invalid=detail;
        } catch (RuntimeException failure) {
            state=sent.get() && !automaticRead?"UNKNOWN":"FAILED";
            detail="UNKNOWN".equals(state)?"提交后未收到可靠回执，请先回查，勿重复提交":"无法执行，请核对连接及指令";
        }
        String status=state, message=detail, receipt=result, invalidReason=invalid;
        return tx.execute(s->{
            var current=db.lock(op.owner(),op.connection()).filter(row->"READY".equals(row.status()) && row.version()==op.revision());
            boolean valid=current.isPresent();
            if (!sent.get()) {
                var fresh=db.lockOperation(op.owner(),op.id()).orElseThrow(Connections::missing);
                if (!Objects.equals(fresh.result(),op.result()) || (resume && !db.webReviewAllowed(op.id()))
                        || (reply!=null && !db.replyCurrent(op.id(),reply))) return fresh;
            }
            int count=db.transition(op.id(),sent.get()?"DISPATCHED":op.state(),status,message,valid?receipt:null,resume);
            var saved=db.operation(op.owner(),op.id()).orElseThrow(Connections::missing);
            // Record this failure before retiring other operations on the same grant.
            if (count==1 && valid && invalidReason!=null) connections.invalidate(a,invalidReason);
            else if (count==1 && valid && !reviewed) db.read(op.id(),a.id(),a.version());
            return saved;
        });
    }

    private Operation pauseForApproval(Operation op,McpApproval.Form form) {
        String sealed=form==null ? null : vault.seal(context(op),json.writeValueAsString(form));
        return tx.execute(s->{
            boolean current=inbox.current(op) && db.lock(op.owner(),op.connection())
                    .filter(row->"READY".equals(row.status()) && row.version()==op.revision()).isPresent();
            if (current && sealed!=null) {
                db.transition(op.id(),"DISPATCHED","PENDING","服务要求本人额外确认，尚未执行",sealed,false);
            } else {
                db.transition(op.id(),"DISPATCHED","FAILED",
                        current?"服务要求暂不支持的确认表单，未执行":"授权或指令已变更，未继续执行",null,current);
            }
            return db.operation(op.owner(),op.id()).orElseThrow(Connections::missing);
        });
    }

    private String bounded(JsonNode result) {
        String raw=result.toString();
        if (raw.length()<=32000) return raw;
        return json.createObjectNode().put("truncated",true).put("preview",ConnectorDirectory.clip(raw,12000)).toString();
    }

    void sample(Operation op) {
        if (db.claim(op.id(),op.tick())!=1) return;
        long tick=op.tick()+1;
        try {
            var t=target(op,false);
            check(t.tool().readOnly());
            var a=t.account();
            Runnable verify=()->{
                check(inbox.watching(op));
                target(op,true);
                var active=db.lockOperation(op.owner(),op.id()).orElseThrow(Connections::missing);
                check(active.tick()==tick && Set.of("ACTIVE","RETRYING").contains(active.state()));
            };
            // Disabling a user blocks the next request, not a receipt already in flight.
            Runnable dispatch=()->tx.executeWithoutResult(s->{
                verify.run();
                check(inbox.ownerActive(op));
            });
            dispatch.run();
            var result=transport.call(a.endpoint(),connections.credential(a),a.spec(),t.tool(),request(op).arguments(),dispatch);
            String hash=Sha256.hex(result.toString());
            tx.executeWithoutResult(s->{
                verify.run();
                boolean changed=!hash.equals(op.lastHash());
                if (db.sampled(op.id(),tick,"ACTIVE",changed?"已收到查询结果":"检查完成，无变化",
                        hash,bounded(result),request(op).intervalSeconds())==1 && changed)
                    inbox.changed(op,tick);
            });
        } catch (RuntimeException error) {
            tx.executeWithoutResult(s->{
                if (error instanceof ConnectorOAuth.AuthorizationLost || error instanceof ConnectorTransport.AuthRequired) {
                    db.lock(op.owner(),op.connection()).filter(a->a.version()==op.revision() && "READY".equals(a.status()))
                            .ifPresent(a->{
                                db.sampled(op.id(),tick,"STOPPED",error.getMessage(),op.lastHash(),null,0);
                                connections.invalidate(a,error.getMessage());
                            });
                    return;
                }
                boolean active=inbox.watching(op) && !(error instanceof McpApproval || error instanceof ConnectorTransport.Changed
                        || error instanceof ConnectorTransport.AuthRequired);
                db.sampled(op.id(),tick,active?"RETRYING":"STOPPED",active?"检查中断，等待重试":error instanceof McpApproval?"服务需要本人确认，已停止自动查询":"事项暂停、结束或权限已变更",
                        op.lastHash(),op.result(),Math.max(300,request(op).intervalSeconds()));
            });
        }
    }
}
