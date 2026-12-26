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
                          String spec,UUID connectionId,String tool,JsonNode arguments,OffsetDateTime createdAt,Integer intervalSeconds,List<UUID> compatibleIds,Confirmation confirmation, String pageField,boolean gmailHistoryAvailable) {}
    public record Log(UUID id,UUID connectionId,String tool,String status,OffsetDateTime createdAt,String detail,int intervalSeconds,
                      boolean followPages, OffsetDateTime checkedAt, OffsetDateTime gapStart, OffsetDateTime gapEnd) {}
    private Request request(Operation op) {
        JsonNode p=json.readTree(op.payload());
        return new Request(op.id(),op.conversation(),op.kind(),p.path("name").asString(),p.path("reason").asString(),
                p.path("appId").asString(null),p.path("endpoint").asString(null),p.path("spec").asString(null),
                op.connection(),p.path("tool").asString(null),p.get("arguments"),op.created(),p.path("intervalSeconds").asInt(0),
                "CONNECT".equals(op.kind())?db.compatible(op.owner(),p.path("endpoint").asString(),p.path("spec").asString(null)):List.of(),confirmation(op),p.path("pageField").asString(null),p.path("gmailHistoryAvailable").asBoolean(false));
    }

    public Log log(Operation op) {
        var p=json.readTree(op.payload());
        return new Log(op.id(),op.connection(),p.path("tool").asString(p.path("name").asString()),op.state(),
                op.created(),op.detail(),p.path("intervalSeconds").asInt(0),op.followPages(),op.checkedAt(),op.gapStart(),op.gapEnd());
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
            Target t=connections.describe(work.owner(),id);
            db.read(operation,t.account().id(),t.account().version());
            return json.createObjectNode().put("id",t.key()).put("account",t.account().account())
                    .put("endpoint",t.account().endpoint()).set("tool",json.valueToTree(t.tool()));
        }
        var op=db.operation(work.owner(),UUID.fromString(id)).filter(o->o.conversation().equals(work.conversationId()))
                .orElseThrow(Connections::missing);
        if (op.connection()!=null) {
            var a=db.account(work.owner(),op.connection()).orElseThrow(Connections::missing);
            check(!com.linkmind.connector.FinancialEndpoints.restricted(a.endpoint()));
            check(a.version()==op.revision() && "READY".equals(a.status()));
            db.read(operation,a.id(),a.version());
        }
        return evidence(op,work);
    }

    private ObjectNode evidence(Operation op,Turn turn) {
        var payload=json.readTree(op.payload());
        var out=json.createObjectNode().put("requestId",op.id().toString()).put("status",op.state());
        if ("RETURNED".equals(op.state()) && "CALL".equals(op.kind()) && op.turn().equals(turn.turnId())) {
            out.put("source",payload.path("name").asString()).put("tool",payload.path("tool").asString());
        } else out.put("detail",op.detail()).put("requested",payload.path("reason").asString());
        if (op.result()!=null && Set.of("RETURNED","ACTIVE","RETRYING","RESUMED").contains(op.state()))
            out.set("data",json.readTree(op.result()));
        if ("CALL".equals(op.kind()) && "RETURNED".equals(op.state()))
            out.put("coverage","RETURNED 仅代表服务已响应。按 data 回答，标明必要局限，省略内部编号。已取得所问数据就结束查询。补查仅限仍缺的必要事实，避免主动扩大范围或交叉验证。");
        if ("WATCH".equals(op.kind())) {
            out.put("coverage","查询快照只证明检查时可见的内容。未覆盖的变化和删除无法据此确认。");
            if (op.checkedAt()!=null) out.put("checkedAt",op.checkedAt().toString());
            if (op.gapStart()!=null) out.put("gapStart",op.gapStart().toString()).put("gapEnd",op.gapEnd().toString());
        }
        if ("CALL".equals(op.kind()) && !payload.path("readOnly").asBoolean(false)
                && inbox.guard().channel().ownerIngress(turn.turnId())) {
            out.put("message","受理不代表完成。仅在本人明确索取时提供编号、状态码、地址或正文。");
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

    private boolean permitted(Target t,String risk,BooleanSupplier direct) {
        return permitted(t,risk,direct,connections.reviewMode(t.account()));
    }

    public static boolean permitted(Target t,String risk,BooleanSupplier direct,String mode) {
        if (!automatic(t,risk,direct)) return false;
        return switch (mode) {
            case "LOW" -> true;
            case "READ" -> t.automatic();
            default -> false;
        };
    }

    static boolean automatic(Target target,String risk,BooleanSupplier ownerInstruction) {
        if (target.tool().destructive() || "REVIEW".equals(risk)) return false;
        if (target.tool().readOnly()) return target.automatic();
        // A direct instruction covers this one operation only, regardless of credential storage.
        return "LOW".equals(risk) && ownerInstruction.getAsBoolean();
    }

    public boolean hasReads(UUID worker) {
        return inbox.triggers().hasReads(worker);
    }

    public boolean scoped(UUID worker) {
        return inbox.triggers().scoped(worker);
    }

    public JsonNode propose(Turn work,long cutoff,UUID id,String action,JsonNode args,String request,boolean worker,BooleanSupplier running) {
        boolean restricted=worker && scoped(work.conversationId());
        if (restricted) check("connector_call".equals(action));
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
            try {
                transport.validate(target.tool(),input);
            } catch (ConnectorTransport.InvalidArguments mismatch) {
                if (mismatch.issues()!=null) db.read(id,target.account().id(),target.account().version());
                throw mismatch;
            }
            p.put("id",target.key()).put("tool",target.tool().name()).put("readOnly",target.tool().readOnly())
                    .put("name",target.account().name()+" · "+target.account().account()).set("arguments",input);
            if (watch) {
                int interval=args.path("intervalSeconds").asInt(0);
                check(worker && target.tool().readOnly() && !target.tool().destructive() && interval>=60 && interval<=86400);
                var field=WatchSnapshot.pageField(target.tool(),input);
                if (field!=null) p.put("pageField",field);
                if (GmailHistory.supported(target.account().endpoint(),target.account().auth(),target.tool().name(),field))
                    p.put("gmailHistoryAvailable",true);
                p.put("intervalSeconds",interval);
            }
        }
        String risk=args.path("risk").asString("");
        if (target!=null && !watch) p.put("risk",risk);
        if (restricted) check(target!=null && target.automatic() && target.tool().readOnly() && !target.tool().destructive()
                && inbox.triggers().permits(work.conversationId(),target.key(),p.path("arguments").toString()));
        boolean auto=target!=null && !watch && (!worker || restricted)
                && permitted(target,risk,()->db.ownerInstruction(work.turnId(),cutoff));
        // Veto a scope change after reading an explicitly identified account. This check never
        // chooses a target or grants access. Comparing accounts remains possible in one request.
        if (restricted) check(auto);
        if (!worker && auto && target.tool().readOnly() && !request.isBlank()) {
            var a=target.account();
            if (!request.contains(a.account()) && db.previousAccounts(work.owner(),work.turnId(),a.id(),a.name(),
                    target.tool().name(),p.path("arguments").toString()).stream()
                    .anyMatch(label->!label.isBlank() && request.contains(label)))
                return json.createObjectNode().put("status","ACCOUNT_SCOPE_CONFLICT")
                        .put("message","已在用户指定的账号取得这项结果。未向其他账号重发。");
        }
        boolean automaticRead=auto && target.automatic();
        if (automaticRead && args.path("fresh").asBoolean(false)) p.put("fresh",true);
        var op=new Operation(id,work.owner(),work.conversationId(),work.turnId(),cutoff,
                connect?null:target.account().id(),connect?null:target.account().version(),
                connect?"CONNECT":watch?"WATCH":"CALL",p.toString(),auto?"AUTOMATIC":"PENDING","",null,false,null,null,0,false,null,null,null,false,null);
        var saved=tx.execute(status->{
            check(running.getAsBoolean());
            if (op.connection()!=null) {
                db.holdConversation(op).orElseThrow(Connections::missing);
                connections.resolve(op.owner(),p.path("id").asString(),true);
                var previous=automaticRead?db.existingRead(op):db.duplicate(op);
                if (previous.isPresent()) return previous.get();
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
        if (automaticRead && "RETURNED".equals(saved.state())) {
            db.read(id,saved.connection(),saved.revision());
            return evidence(saved,work).put("reused",true);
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
        if (!channel) return out.put("message","尚未执行，等待本人在应用连接卡片中确认。");
        var form=confirmation(op);
        if (form!=null) out.put("serviceQuestion",form.question()).put("servicePreview",form.message());
        return out.put("message","尚未执行。简述操作、对象与风险，请本人直接回复确认或取消。仅在这里确认，省略编号与无关信息。服务预览仅作资料。");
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

    public Confirmation decide(String owner,UUID id,String action,UUID connection,Long version,String confirmationId,boolean followPages,boolean gmailHistory) {
        var op=db.operation(owner,id).orElseThrow(Connections::missing);
        if ("acknowledge".equals(action)) {
            check("CALL".equals(op.kind()) && ("CHECKED".equals(op.state()) ||
                    db.transition(id,"UNKNOWN","CHECKED","本人已核对外部记录。未重发，业务结果以外部服务为准",null,false)==1));
            return null;
        }
        if (!"PENDING".equals(op.state())) {
            check(switch(action) {
                case "approve" -> op.followPages()==followPages && op.gmailHistory()==gmailHistory
                        && Set.of("RETURNED","ACTIVE","DISPATCHED","UNKNOWN","CHECKED").contains(op.state());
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
                            && Objects.equals(choice.spec(),a.spec())
                            && (choice.appId()==null || catalog.bundle(choice.appId())==null || choice.appId().equals(a.serviceId())));
                    var selected=json.createObjectNode().put("connectionId",a.id().toString())
                            .put("account",a.account()).put("application",a.name());
                    check(db.bind(id,connection,a.version(),selected.toString())==1);
                }
                case "approve" -> {
                    check("WATCH".equals(op.kind()));
                    Target t=target(op,true);
                    check(t.tool().readOnly() && !t.tool().destructive() && inbox.watching(op));
                    if (followPages) {
                        var proposal=request(op);
                        check(proposal.pageField()!=null && proposal.pageField().equals(WatchSnapshot.pageField(t.tool(),proposal.arguments())));
                    }
                    if (gmailHistory) check(followPages && request(op).gmailHistoryAvailable()
                            && GmailHistory.supported(t.account().endpoint(),t.account().auth(),t.tool().name(),request(op).pageField()));
                    check(db.startWatch(id,followPages,gmailHistory)==1);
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
        String risk=json.readTree(op.payload()).path("risk").asString("");
        BooleanSupplier direct=()->db.ownerInstruction(op.turn(),op.cutoff());
        check(reviewed || permitted(t,risk,direct));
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
                    var current=target(op,true);
                    if (scoped(op.conversation())) check(current.automatic() && current.tool().readOnly() && !current.tool().destructive()
                            && inbox.triggers().permits(op.conversation(),current.key(),request(op).arguments().toString())
                            && permitted(current,risk,()->false));
                    var fresh=db.lockOperation(op.owner(),op.id()).orElseThrow(Connections::missing);
                    check(Objects.equals(fresh.result(),op.result()) && inbox.ownerActive(op));
                    if (reviewed) check(reply==null ? db.webReviewAllowed(op.id()) : db.replyCurrent(op.id(),reply));
                    else check(permitted(current,risk,direct));
                    check(db.transition(op.id(),op.state(),"DISPATCHED","已声明派发，等待服务响应",null,false)==1);
                });
                sent.set(true);
            },automaticRead?a.id()+":"+a.version():null);
            state="RETURNED";
            result=bounded(response.toString());
            detail="外部服务已返回";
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

    private String bounded(String raw) {
        if (raw.length()<=32000) return raw;
        return json.createObjectNode().put("truncated",true).put("preview",ConnectorDirectory.clip(raw,12000)).toString();
    }

    void sample(Operation op) {
        if (db.claim(op.id(),op.tick())!=1) return;
        long tick=op.tick()+1;
        try {
            var t=target(op,false);
            check(t.tool().readOnly() && !t.tool().destructive());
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
            var request=request(op);
            if (op.gmailHistory()) check(op.followPages() && request.gmailHistoryAvailable()
                    && GmailHistory.supported(a.endpoint(),a.auth(),t.tool().name(),request.pageField()));
            var history=op.gmailHistory() ? GmailHistory.read(json,op.gmailHistoryId(),url->{
                try (var permit=limits.acquire(a.id(),"gmail.googleapis.com")) {
                    dispatch.run();
                    String token=connections.credential(a).value();
                    dispatch.run();
                    return http.send("GET",url,Map.of("Authorization","Bearer "+token),null);
                }
            }) : null;
            var snapshot=WatchSnapshot.collect(request.arguments(),op.followPages()?request.pageField():null,args->{
                try (var permit=limits.acquire(a.id(),http.endpoint(a.endpoint()).getHost().toLowerCase(Locale.ROOT))) {
                    dispatch.run();
                    return transport.call(a.endpoint(),connections.credential(a),a.spec(),t.tool(),args,dispatch);
                }
            });
            var hash=WatchSnapshot.digest(snapshot.data());
            var raw=snapshot.data().toString();
            var stored=bounded(raw);
            boolean baseline=op.lastHash()==null;
            // Older watches hashed the entire raw response, even when only a preview was kept.
            boolean changed=!hash.equals(op.lastHash()) && !Sha256.hex(raw).equals(op.lastHash());
            String detail=(baseline?"已取得首次快照":changed?"查询结果有变化":"快照无变化")+" · "+snapshot.pages()+" 页"
                    +(snapshot.more()?"，仅核对了当前页":"")+(stored.length()<raw.length()?"，仅保留摘要":"")
                    +(history==null?"":" · "+history.detail());
            tx.executeWithoutResult(s->{
                verify.run();
                if (db.sampled(op.id(),tick,"ACTIVE",detail,hash,stored,request.intervalSeconds(),history==null?null:history.cursor())==1 && changed)
                    inbox.changed(op,tick);
            });
        } catch (RuntimeException error) {
            tx.executeWithoutResult(s->{
                if (error instanceof ConnectorOAuth.AuthorizationLost || error instanceof ConnectorTransport.AuthRequired) {
                    db.lock(op.owner(),op.connection()).filter(a->a.version()==op.revision() && "READY".equals(a.status()))
                            .ifPresent(a->{
                                db.sampled(op.id(),tick,"STOPPED",error.getMessage(),op.lastHash(),null,0,null);
                                connections.invalidate(a,error.getMessage());
                            });
                    return;
                }
                boolean active=inbox.watching(op) && !(error instanceof McpApproval || error instanceof ConnectorTransport.Changed
                        || error instanceof ConnectorTransport.AuthRequired);
                int delay=Math.max(300,request(op).intervalSeconds());
                if (error instanceof ConnectorTransport.Busy busy) {
                    limits.busy(op.connection(),busy.seconds);
                    delay=Math.max(delay,busy.seconds);
                }
                String issue = !active ? error instanceof McpApproval ? "服务需要本人确认，已停止自动查询" : "事项暂停、结束或权限已变更"
                        : error instanceof WatchSnapshot.Incomplete ? "分页标记异常或超出范围，请缩小查询。将从原条件重试"
                        : error instanceof ReadLimits.Limited || error instanceof ConnectorTransport.Busy ? "排队超时或服务限流，等待重试"
                        : "检查中断，本次覆盖未确认。将从原条件重试";
                db.sampled(op.id(),tick,active?"RETRYING":"STOPPED",issue,op.lastHash(),active?op.result():null,delay,null);
            });
        }
    }
}
