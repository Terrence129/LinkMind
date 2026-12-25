package com.linkmind.finance.data.source;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.agent.tool.AgentTool.*;
import com.linkmind.connector.finance.SourceReader;
import com.linkmind.conversation.assistant.OriginMapper;
import com.linkmind.conversation.context.InputGuard;
import com.linkmind.conversation.result.*;
import com.linkmind.conversation.result.ResultProvider.ResultRef;
import com.linkmind.conversation.tool.ToolExecution;
import com.linkmind.conversation.turn.*;
import com.linkmind.finance.data.evidence.*;
import com.linkmind.finance.data.evidence.SourceResults.*;
import com.linkmind.finance.data.instrument.*;
import com.linkmind.finance.data.instrument.Instruments.Match;
import com.linkmind.finance.data.source.Access.Purpose;
import com.linkmind.finance.input.PrivateInputs;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import static com.linkmind.finance.data.source.Access.OWNER_WEB;
import static com.linkmind.finance.data.source.SourceRequest.*;
import static com.linkmind.finance.data.source.SourceGap.*;

/** Owner-only terminal reads. Never put a data row, identifier or provider response into the agent journal. */
@Component
record SourceTools(ToolExecution tools,InputGuard guard,OriginMapper origins,ResultBindings bindings,
                   SourceResults results,Instruments instruments,SourceReader reader,SourceRights rights,
                   EvidenceStore evidence,PrivateInputs inputs,ObjectMapper json) implements AgentTool.Provider {
    @Bean static TurnJournal.ProtectedTool protectInstrument() { return new TurnJournal.ProtectedTool(IDENTITY,Set.of("NO_LOCAL_INSTRUMENT")); }
    @Bean static TurnJournal.ProtectedTool protectFinancialData() { return new TurnJournal.ProtectedTool(DATA,SourceGap.CODES); }
    @Bean static TurnJournal.ProtectedTool protectEvidence() { return new TurnJournal.ProtectedTool(EVIDENCE,Set.of("NO_FINANCIAL_EVIDENCE","EVIDENCE_AMBIGUOUS")); }

    @Override public List<AgentTool> tools(Scope scope) {
        if (!scope.allowed() || !scope.webOwner()) return List.of();
        boolean local=rights.db().hasIdentities(scope.owner());
        boolean data=local || !rights.db().sources(scope.owner(),"HK","fx").isEmpty();
        return definitions(json).stream().filter(d -> switch(d.name()) {
            case IDENTITY -> local;
            case DATA -> data;
            default -> true;
        }).map(d->new AgentTool(d,Policy.DIRECT,c->execute(scope,d,c))).toList();
    }

    private Turn.ToolProgress execute(Scope scope,Definition definition,Call call) {
        var dispatch=tools.authorizeTool(call.turn(),call.step(),call.id(),definition,true,
                call.arguments()!=null && call.arguments().isObject(),call.budget().stopped());
        if (!dispatch.acquired()) return dispatch.progress();
        var turn=call.turn();
        var op=dispatch.progress().operationId();
        Outcome outcome;
        try {
            var origin=origins.web(scope.owner(),scope.conversationId(),turn.turnId(),op).orElseThrow(SourceTools::denied);
            BooleanSupplier active=()->{
                try {
                    return scope.webOwner() && scope.allowed() && scope.turn().turnId().equals(turn.turnId())
                            && call.budget().stopped()==null && guard.modelInputsCurrent(turn,call.step())
                            && origins.web(scope.owner(),scope.conversationId(),turn.turnId(),op).filter(origin::equals).isPresent();
                } catch (RuntimeException unavailable) { return false; }
            };
            if (!active.getAsBoolean()) throw denied();
            var request=parse(definition,call.arguments(),Instant.now());
            var quotes=new ArrayList<ReadResult>(1);
            var receipt=switch(definition.name()) {
                case IDENTITY -> resolve(scope.owner(),request);
                case DATA -> data(scope,request,op,Instant.now().plusMillis(Math.min(call.budget().remaining(),30_000)),active,quotes::add);
                case EVIDENCE -> inspect(scope,origin.messageId(),request);
                default -> throw denied();
            };
            if (!active.getAsBoolean()) throw denied();
            var ref=new ResultRef(scope.owner(),scope.conversationId(),UUID.randomUUID(),1,null);
            var open=results.opening(ref,receipt);
            bindings.stage(scope.owner(),scope.conversationId(),turn.turnId(),op,results.name(),ref.resultId(),null,null,()->{
                open.run();
                for (var quote:quotes) evidence.retainQuotes(scope.owner(),quote,receipt.grants());
            });
            outcome=new Outcome("SUCCEEDED",null,null);
        } catch (Missing missing) {
            outcome=new Outcome("FAILED",missing.getMessage(),null);
        } catch (SecurityException | ResponseStatusException unavailable) {
            outcome=new Outcome("SKIPPED","TOOL_ACCESS_CHANGED",null);
        } catch (IllegalArgumentException | DateTimeException malformed) {
            outcome=new Outcome("SKIPPED","TOOL_ARGUMENTS",null);
        } catch (RuntimeException failure) {
            outcome=new Outcome("FAILED","MATERIAL_UNAVAILABLE",null);
        }
        return tools.settleTool(turn,call.id(),outcome);
    }

    Receipt inspect(Scope scope,UUID message,SourceRequest request) {
        var materials=inputs.bound(scope).stream().filter(m->"filing".equals(m.kind())).toList();
        var selection=bindings.selection(scope.owner(),scope.conversationId(),message);
        if (materials.isEmpty()) {
            if (selection.isEmpty()) throw new Missing(NO_FINANCIAL_EVIDENCE);
            return results.selected(scope.owner(),scope.conversationId(),message,selection.get(),request.page());
        }
        if (selection.isPresent()) throw new Missing(EVIDENCE_AMBIGUOUS);
        var expiry=Instant.now().plusSeconds(900);
        var grants=new HashSet<UUID>();
        var ids=new ArrayList<UUID>();
        for (var m:materials) {
            inputs.checkOrigin(scope.owner(),scope.conversationId(),m.privateInputRef(),message);
            ids.add(m.privateInputRef());
            grants.add(m.rightsRef());
            if (expiry.isAfter(m.expiresAt())) expiry=m.expiresAt();
        }
        return new Receipt(request.asOf(),KnowledgeView.SYSTEM,expiry,"原件与表格核对。提取候选须按原件确认单位、范围和归属。",
                "本人确认的本地材料",grants,List.of(),ids,List.of(),request.page());
    }

    Receipt resolve(String owner,SourceRequest r) {
        var matches=matches(owner,r,r.subjects().getFirst());
        if (matches.isEmpty()) throw new Missing(NO_LOCAL_INSTRUMENT);
        return candidates(owner,r,matches,matches.size()==1?"已按生效日期定位证券关系。":"存在多项匹配，请核对市场、股份类别与柜台。");
    }

    private List<Match> matches(String owner,SourceRequest r,String symbol) {
        return instruments.resolve(owner,symbol,r.market(),r.period().end(),r.asOf(),r.view(),r.level(),Purpose.DISPLAY,OWNER_WEB);
    }

    private Receipt candidates(String owner,SourceRequest r,List<Match> matches,String title) {
        var grants=new HashSet<UUID>();
        matches.forEach(m->grants.addAll(m.rightsRefs()));
        var lines=matches.stream().map(SourceResults::identity).toList();
        return new Receipt(r.asOf(),r.view(),expires(owner,grants),title,"证券关系 · "+r.period().end(),grants,lines,
                List.of(),List.of(),r.page());
    }

    Receipt data(Scope scope,SourceRequest r,UUID operation,Instant deadline,BooleanSupplier active,
                 java.util.function.Consumer<ReadResult> capture) {
        String owner=scope.owner();
        var grants=new HashSet<UUID>();
        var labels=new LinkedHashMap<Subject,String>();
        if (r.dataset().equals("fx")) {
            var pair=UUID.nameUUIDFromBytes("ISO4217:CNY/HKD".getBytes(StandardCharsets.US_ASCII));
            labels.put(new Subject(pair,null,null,null,r.period().end()),"CNY/HKD");
        }
        for (var symbol:r.subjects()) {
            var list=matches(owner,r,symbol);
            if (list.isEmpty()) throw new Missing(NO_LOCAL_INSTRUMENT);
            if (list.size()!=1) return candidates(owner,r,list,"证券关系存在歧义，本次没有向数据商发送查询。");
            var m=list.getFirst();
            grants.addAll(m.rightsRefs());
            labels.put(m.subject(),m.symbol()==null?m.label():m.symbol()+" · "+m.label());
        }
        var q=new Query(List.copyOf(labels.keySet()),r.fields(),r.period(),r.asOf(),r.view(),r.freshness(),r.adjustment());
        if (r.freshness()!=Query.Freshness.REFRESH && r.freshness()!=Query.Freshness.REALTIME
                && !Set.of("quote","daily","fx","filing").contains(r.dataset())) {
            var local=history(owner,r,q,grants);
            if (local.isPresent()) return local.get();
        }
        if (!r.online()) throw new Missing(FINANCE_LOCAL_ONLY);
        if (!inputs.bound(scope).isEmpty()) throw new Missing(FINANCE_PRIVATE_INPUT);
        var fields=r.fields().stream().map(Query.Field::metric).toList();
        var sources=rights.db().sources(owner,r.market(),r.dataset()).stream()
                .filter(g->!"LOCAL".equals(g.protocol()) && !"connector".equals(g.family()))
                .filter(g->{
                    var p=rights.policy(g);
                    return p.fields().containsAll(fields) && p.permits(Purpose.READ,OWNER_WEB) && p.permits(Purpose.DISPLAY,OWNER_WEB)
                            && ("hkma".equals(g.family()) || p.permits(Purpose.SEND_IDENTIFIER,g.family()));
                }).sorted(Comparator.comparingInt(g->priority(g,q))).toList();
        if (sources.isEmpty()) throw new Missing(FINANCE_PERMISSION);
        var g=sources.getFirst();
        var policy=rights.policy(g);
        if (policy.unitCostMicros()==null || policy.unitCostMicros()!=0)
            throw new Missing(FINANCE_COST);
        if (policy.cacheSeconds()<=0) throw new Missing(FINANCE_RETENTION);
        var access=new Access(owner,g.id(),g.version(),g.family(),Access.Protocol.valueOf(g.protocol()),
                Purpose.DISPLAY,OWNER_WEB,g.market(),g.dataset(),g.region(),operation,g.expiresAt(),
                new Access.Budget(deadline,8,16*1024*1024,2,0,0));
        BooleanSupplier allowed=()->active.getAsBoolean() && (grants.isEmpty() || rights.allows(owner,grants,Purpose.DISPLAY,OWNER_WEB));
        var response=reader.read(q,access,allowed);
        if (!active.getAsBoolean()) throw denied();
        if (response.items().stream().noneMatch(i->i.quality().presence()==Quality.Presence.AVAILABLE)) {
            String reason=response.gaps().isEmpty()?"missing":response.gaps().getFirst();
            throw new Missing(failure(reason));
        }
        grants.add(g.id());
        grants.add(response.rightsRef());
        var rows=new ArrayList<Line>();
        boolean partial=false;
        for (var item:response.items()) {
            var next=SourceResults.observed(labels.get(item.subject()),item,r.fields());
            if (rows.size()+next.size()>4096) { partial=true; break; }
            rows.addAll(next);
            partial|=!item.quality().flags().isEmpty() || item.quality().presence()!=Quality.Presence.AVAILABLE;
        }
        var received=response.items().stream().map(ReadResult.Item::time).filter(Objects::nonNull)
                .map(InformationTime::receivedAt).min(Instant::compareTo).orElseThrow(SourceTools::denied);
        var until=expires(owner,grants,received);
        if (!until.isAfter(Instant.now())) throw new Missing(FINANCE_RETENTION);
        if (!partial && "quote".equals(r.dataset()) && response.items().size()==labels.size()) capture.accept(response);
        String summary=(partial?"部分数据缺失、延迟或待核对，请查看各行状态。":"已按请求取得数据。")
                +"本次派发 "+response.requests()+" 次，未发生付费。";
        return new Receipt(r.freshness()==Query.Freshness.HISTORICAL?r.asOf():Instant.now(),r.view(),until,
                summary,context(r),grants,rows,List.of(),List.of(),r.page());
    }

    private int priority(RightsMapper.Grant g,Query query) {
        var p=rights.policy(g);
        int cost=Objects.equals(p.unitCostMicros(),0L) && p.cacheSeconds()>0?0:10;
        int delay=query.freshness()==Query.Freshness.REALTIME && p.delaySeconds()!=0?2:0;
        return cost+delay+("MCP".equals(g.protocol())?0:1);
    }

    private Optional<Receipt> history(String owner,SourceRequest r,Query q,Set<UUID> identity) {
        var refs=new LinkedHashSet<FactRef>();
        var grants=new HashSet<>(identity);
        var expiry=Instant.now().plusSeconds(900);
        for (var s:q.subjects()) for (var field:q.fields()) {
            var issuer=new Subject(s.issuerId(),null,null,null,s.effectiveOn());
            var records=evidence.history(owner,issuer,field.metric(),q.period().from(),q.period().end(),
                    q.asOf(),q.view(),Purpose.DISPLAY,OWNER_WEB).stream()
                    .filter(f->!f.time().privateImport() && f.subject().securityId()==null && field.unit().equals(f.unit())
                            && f.market().equals(r.market()) && field.currency().equals(f.currency())).toList();
            if (records.isEmpty()) return Optional.empty();
            for (var f:records) {
                grants.add(f.rightsRef());
                refs.add(f.ref());
                if (refs.size()>256) throw new Missing(FINANCE_RANGE);
                if (expiry.isAfter(f.expiresAt())) expiry=f.expiresAt();
            }
        }
        if (refs.isEmpty() || !rights.allows(owner,grants,Purpose.REPLAY,OWNER_WEB)
                || evidence.resolveAll(owner,refs,r.asOf(),r.view(),Purpose.DISPLAY,OWNER_WEB).size()!=refs.size()) return Optional.empty();
        Instant cap=expires(owner,grants);
        return Optional.of(new Receipt(r.asOf(),r.view(),expiry.isBefore(cap)?expiry:cap,
                "按已留存原件重建。原报与订正按所选知识时点区分。",context(r),grants,List.of(),List.of(),List.copyOf(refs),r.page()));
    }

    private Instant expires(String owner,Set<UUID> grants) {
        return expires(owner,grants,Instant.now());
    }

    private Instant expires(String owner,Set<UUID> grants,Instant now) {
        var expiry=now.plusSeconds(900);
        var current=rights.db().currentBatch(owner,grants);
        if (current.size()!=grants.size()) throw denied();
        for (var grant:current) {
            if (expiry.isAfter(grant.expiresAt())) expiry=grant.expiresAt();
            long seconds=rights.policy(grant).cacheSeconds();
            if (seconds<=0) throw denied();
            if (seconds<900 && expiry.isAfter(now.plusSeconds(seconds))) expiry=now.plusSeconds(seconds);
        }
        return expiry;
    }

    private static String context(SourceRequest r) {
        String view=switch(r.view()) {case SYSTEM->"系统所知"; case PUBLIC->"公开时点"; case PROVIDER->"供应商所知";};
        String range=r.period().from().equals(r.period().end())?r.period().end().toString():r.period().from()+" 至 "+r.period().end();
        String intent=switch(r.freshness()) {
            case LATEST -> "查最近一期";
            case REALTIME -> "请求实时数据";
            case REFRESH -> "重新查询";
            case HISTORICAL -> "历史截点";
        };
        String adjustment="daily".equals(r.dataset())?switch(r.adjustment().method()) {
            case NONE -> " · 未复权";
            case FORWARD -> " · 请求前复权，锚点 "+r.adjustment().anchor();
            case BACKWARD -> " · 请求后复权，锚点 "+r.adjustment().anchor();
            case TOTAL_RETURN -> " · 请求含分红总回报";
        }:"";
        return view+" · "+range+" · "+intent+adjustment;
    }

    private static final class Missing extends RuntimeException {
        Missing(SourceGap gap) { super(gap.name(),null,false,false); }
    }

    private static SourceGap failure(String reason) {
        return switch(reason) {
            case "network_unavailable","deadline" -> FINANCE_NETWORK;
            case "rate_limited","daily_limited","cooldown","quota_unknown","budget" -> FINANCE_QUOTA;
            case "historical_version_unavailable","delivery_evidence_unavailable" -> FINANCE_HISTORICAL;
            case "permission_denied","identifier_denied","tool_not_authorized","quote_not_authorized","review_required" -> FINANCE_PERMISSION;
            default -> NO_FINANCIAL_DATA;
        };
    }
    private static SecurityException denied() { return new SecurityException("TOOL_ACCESS_CHANGED"); }
}
