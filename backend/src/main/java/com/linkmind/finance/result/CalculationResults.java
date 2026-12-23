package com.linkmind.finance.result;

import com.linkmind.agent.tool.AgentTool.Scope;
import com.linkmind.conversation.assistant.OriginMapper;
import com.linkmind.conversation.result.*;
import com.linkmind.finance.calculation.*;
import com.linkmind.finance.data.evidence.*;
import com.linkmind.finance.data.source.Access.Purpose;
import com.linkmind.finance.data.source.KnowledgeView;
import tools.jackson.databind.ObjectMapper;
import com.linkmind.finance.input.PrivateInputs;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;

/** V owns visibility and the command CAS. Without an explicit archive choice these graphs are short-lived.
 * Each read re-resolves every private input under its current rights, including those of a selected parent. */
@Service
public final class CalculationResults implements ResultProvider {
    private static final Set<String> OUTPUT=Set.of("copy","print","export","speech");
    private record Revision(UUID base,CalcInput input,List<UUID> materials,Snapshot evidence,ResultRef parent,
                            Instant asOf,Instant expires,String status) {
        @Override public String toString() { return "Revision[restricted]"; }
    }
    private record Read(Revision revision,VerifiedFacts facts,CalcResult result) {}

    private record Legacy(UUID base,Instant asOf,Instant expires,Supplier<Optional<JsonNode>> read) {
        JsonNode value(ReaderContext reader) {
            if (reader.destinationRef()!=null || !(OUTPUT.contains(reader.purpose()) || "display".equals(reader.purpose())))
                throw new IllegalArgumentException("private");
            var authorized=read.get().orElseThrow(IllegalArgumentException::new);
            if (OUTPUT.contains(reader.purpose()) && !authorized.path("sources").isEmpty())
                throw new IllegalArgumentException("export_unavailable");
            return authorized;
        }
    }

    private final TemporaryResults<ResultRef,Legacy> legacy=new TemporaryResults<>();
    private final TemporaryResults<ResultRef,Revision> revisions=new TemporaryResults<>();
    private final ResultBindings bindings;
    private final PrivateInputs inputs;
    private final OriginMapper origins;
    private final CalculationEvidence documents;
    private final CalculationSharing sharing;
    private final ObjectMapper json;

    public CalculationResults(ResultBindings bindings,PrivateInputs inputs,OriginMapper origins,
                              CalculationEvidence documents,ObjectMapper json,CalculationSharing sharing) {
        this.sharing=sharing;
        this.documents=documents;
        this.json=json;
        this.bindings=bindings;
        this.inputs=inputs;
        this.origins=origins;
    }

    @Override public String name() { return "calculation"; }

    @Scheduled(fixedDelay=60000)
    public void expire() {
        revisions.expire();
        legacy.expire();
    }

    /** The guarded model path removes v1 receipts when a v2 definition accepted legacy arguments.
     * Only retain a reference to the validated request, not the source or the computed receipt. */
    public void stageLegacy(Scope scope,UUID operation,Supplier<Optional<JsonNode>> read) {
        if (!scope.allowed() || !scope.webOwner()) throw new IllegalArgumentException("not_owner");
        var now=Instant.now();
        var data=new Legacy(UUID.randomUUID(),now,now.plus(Duration.ofHours(4)),read);
        var ref=new ResultRef(scope.owner(),scope.conversationId(),UUID.randomUUID(),1,null);
        bindings.stage(ref.owner(),ref.conversationId(),scope.turn().turnId(),operation,name(),ref.resultId(),null,null,
                ()->legacy.add(ref,data,data.expires()));
    }

    public void stage(Scope scope,UUID operation,JsonNode arguments) {
        if (!scope.allowed() || !scope.webOwner()) throw new IllegalArgumentException("not_owner");
        var owner=scope.owner();
        var conversation=scope.conversationId();
        var turn=scope.turn().turnId();
        var origin=origins.web(owner,conversation,turn,operation).orElseThrow(IllegalArgumentException::new);
        var available=inputs.bound(scope).stream().filter(m->"filing".equals(m.kind())).toList();
        var facts=available.isEmpty()?List.<Fact>of():inputs.facts(scope);
        var input=CalculationRequest.parse(arguments,facts);
        var refs=new LinkedHashSet<FactRef>();
        boolean usesParent=false;
        for (var operand:input.operands()) {
            if (operand.factRef()!=null) refs.add(operand.factRef());
            if (operand.nodeId()!=null) usesParent=true;
        }
        var rights=new HashSet<UUID>();
        for (var fact:facts) if (refs.remove(fact.ref())) rights.add(fact.rightsRef());
        var now=Instant.now();
        var expiry=now.plus(Duration.ofHours(4));
        var members=new ArrayList<UUID>();
        for (var m:available) if (rights.remove(m.rightsRef())) {
            members.add(m.privateInputRef());
            if (m.expiresAt().isBefore(expiry)) expiry=m.expiresAt();
        }
        if (!rights.isEmpty()) throw new IllegalArgumentException("unbound_source");
        var base=UUID.randomUUID();
        Snapshot evidence=null;
        if (!refs.isEmpty()) {
            var rows=documents.resolve(json,owner,refs,now,Purpose.CALCULATE);
            for (var fact:rows) if (fact.expiresAt().isBefore(expiry)) expiry=fact.expiresAt();
            var grants=rows.stream().map(Fact::rightsRef).distinct().sorted().toList();
            evidence=new Snapshot(base,null,now,KnowledgeView.SYSTEM,List.copyOf(refs),grants,expiry);
        }
        ResultRef parent=null;
        if (usesParent) {
            var selected=bindings.selection(owner,conversation,origin.messageId()).orElseThrow(IllegalArgumentException::new);
            parent=new ResultRef(owner,conversation,selected.resultId(),selected.rev(),null);
            var previous=revision(parent);
            if (previous.expires().isBefore(expiry)) expiry=previous.expires();
            for (var current=parent; current!=null; current=revision(current).parent())
                for (var id:revision(current).materials()) inputs.checkOrigin(owner,conversation,id,origin.messageId());
        }
        var data=new Revision(base,input,List.copyOf(members),evidence,parent,now,expiry,
                input.scenario().isEmpty()?"base":"scenario");
        var ref=new ResultRef(owner,conversation,UUID.randomUUID(),1,null);
        evaluate(ref,data,new ReaderContext("display",null,null,false),0);
        bindings.stage(owner,conversation,turn,operation,name(),ref.resultId(),null,null,
                ()->revisions.add(ref,data,data.expires()));
    }

    private Revision revision(ResultRef ref) {
        var data=revisions.get(ref);
        if (data==null) throw new IllegalArgumentException("expired");
        return data;
    }

    private Read evaluate(ResultRef ref,Revision data,ReaderContext reader,int depth) {
        if (reader.destinationRef()!=null || depth>8 || !(OUTPUT.contains(reader.purpose())
                || Set.of("display","evidence","preview","apply","end").contains(reader.purpose())))
            throw new IllegalArgumentException("unavailable");
        var needed=new HashSet<FactRef>();
        for (var o:data.input().operands()) if (o.factRef()!=null) needed.add(o.factRef());
        var facts=new ArrayList<Fact>();
        var snapshot=data.evidence();
        if (reader.write() && (!data.materials().isEmpty() || snapshot!=null)) {
            var grants=new HashSet<UUID>();
            for (var id:data.materials()) grants.add(inputs.read(ref.owner(),ref.conversationId(),id,reader.device(),
                    "calculate").rightsRef());
            if (snapshot!=null) grants.addAll(snapshot.rightsRef());
            inputs.lockForResult(ref.owner(),ref.conversationId(),grants);
        }
        if (snapshot!=null) {
            var purpose=OUTPUT.contains(reader.purpose())?Purpose.EXPORT:Purpose.DISPLAY;
            for (var f:documents.resolve(json,ref.owner(),snapshot.members(),snapshot.asOf(),purpose)) {
                if (!needed.remove(f.ref()) || !snapshot.rightsRef().contains(f.rightsRef()))
                    throw new IllegalArgumentException("changed_evidence");
                facts.add(f);
            }
        }
        for (var id:data.materials()) {
            String purpose=OUTPUT.contains(reader.purpose())?"export":
                    Set.of("display","evidence").contains(reader.purpose())?"display":"calculate";
            for (var f:inputs.facts(ref.owner(),ref.conversationId(),id,reader.device(),purpose))
                if (needed.remove(f.ref())) facts.add(f);
        }
        if (!needed.isEmpty()) throw new IllegalArgumentException("material_unavailable");
        var entries=VerifiedFacts.of(facts).facts();
        var nodes=new HashMap<String,VerifiedFacts.Entry>();
        if (data.parent()!=null) {
            var source=evaluate(data.parent(),revision(data.parent()),reader,depth+1);
            for (var operand:data.input().operands()) {
                if (operand.nodeId()==null) continue;
                var node=source.result().nodes().stream().filter(n->n.nodeId().equals(operand.nodeId())
                        && n.source()==null && n.value()!=null).findFirst().orElseThrow(IllegalArgumentException::new);
                nodes.put(operand.nodeId(),derived(source,node));
            }
        }
        var verified=new VerifiedFacts(entries,nodes);
        return new Read(data,verified,Calculations.evaluate(data.input(),verified));
    }

    private static VerifiedFacts.Entry derived(Read source,CalcResult.Node node) {
        var input=source.revision().input();
        var anchor=input.operands().stream().filter(o -> input.method().equals("sumOfParts")
                ? o.role().equals("holdingClaims") : node.inputs().contains("input."+o.role()))
                .findFirst().orElse(input.operands().getFirst());
        var q=anchor.literal()!=null?anchor.literal().quantity():anchor.factRef()!=null
                ?source.facts().facts().get(anchor.factRef()).quantity():source.facts().nodes().get(anchor.nodeId()).quantity();
        if (q==null || node.period()==null) throw new IllegalArgumentException("missing_node_basis");
        var n=new BigDecimal(node.value());
        var quality=node.quality();
        if (n.scale()>24) {
            n=n.setScale(24,RoundingMode.HALF_EVEN);
            quality=quality.with(Quality.Flag.ESTIMATED,"rounded_for_operand");
        }
        String metric=switch(input.method()) {
            case "transition" -> node.nodeId().replaceFirst("^(fcff|nopat)[1-9][0-9]*$","$1");
            case "quarter","ttm" -> q.metric();
            default -> node.nodeId();
        };
        var value=new Operand.Quantity(n.toPlainString(),node.unit(),node.currency(),1,node.period(),
                metric,q.subject(),q.scope(),q.comparabilityId());
        return new VerifiedFacts.Entry(value,quality);
    }

    private CalculationSharing.Consent audience(ResultRef ref,ReaderContext reader) {
        var sources=new ArrayList<Snapshot>();
        for (var current=ref;current!=null;) {
            var data=revision(current);
            // Every leaf must be an independently authorized public fact. Never share free-form
            // assumptions, an uploaded table or any calculation derived from a private parent.
            if (!data.materials().isEmpty() || !data.input().scenario().isEmpty()
                    || data.input().operands().stream().anyMatch(o->o.literal()!=null))
                throw new IllegalArgumentException("private");
            if (data.evidence()!=null) sources.add(data.evidence());
            current=data.parent();
        }
        return sharing.authorize(ref,reader,sources);
    }

    private Optional<Access> sharedAccess(ResultRef ref,ReaderContext reader) {
        try {
            var data=revision(ref);
            var consent=audience(ref,reader);
            evaluate(ref,data,new ReaderContext("display",null,null,false),0);
            return Optional.of(new Access(data.base(),data.status(),0,consent.epoch(),
                    data.expires().atOffset(ZoneOffset.UTC),false));
        } catch (IllegalArgumentException | ResponseStatusException denied) { return Optional.empty(); }
    }

    @Override public Optional<Access> deliveryAccess(ResultRef ref,ReaderContext reader) {
        return "share".equals(reader.purpose())?sharedAccess(ref,reader):Optional.empty();
    }

    @Override public Optional<Access> access(ResultRef ref,ReaderContext reader) {
        if ("sharePreview".equals(reader.purpose())) return sharedAccess(ref,reader);
        try {
            var old=legacy.get(ref);
            if (old!=null) {
                old.value(reader);
                return Optional.of(new Access(old.base(),"base",0,old.base().toString(),
                        old.expires().atOffset(ZoneOffset.UTC),false));
            }
            var data=revision(ref);
            evaluate(ref,data,reader,0);
            return Optional.of(new Access(data.base(),data.status(),0,data.base().toString(),
                    data.expires().atOffset(ZoneOffset.UTC),false));
        } catch (IllegalArgumentException | ResponseStatusException denied) { return Optional.empty(); }
    }

    @Override public Projection project(ResultRef ref,ReaderContext reader,ResultLink link) {
        if ("sharePreview".equals(reader.purpose())) {
            var consent=audience(ref,reader);
            var data=revision(ref);
            var read=evaluate(ref,data,new ReaderContext("display",null,null,false),0);
            return CalculationProjection.forAudience(data.input(),read.result(),link,data.base(),data.asOf(),consent.attributions());
        }
        var old=legacy.get(ref);
        if (old!=null) return LegacyProjection.project(old.value(reader),link,old.base(),old.asOf());
        var read=evaluate(ref,revision(ref),reader,0);
        var data=read.revision();
        return CalculationProjection.project(data.input(),read.result(),link,data.base(),data.asOf());
    }

    @Override public Optional<Projection.Detail> evidence(ResultRef ref,ReaderContext reader,String item) {
        return CalculationProjection.detail(evaluate(ref,revision(ref),reader,0).result(),item);
    }

    @Override public Projection preview(ResultRef ref,Map<String,String> values,ReaderContext reader,ResultLink link) {
        var read=evaluate(ref,revision(ref),reader,0);
        var data=read.revision();
        var input=CalculationProjection.change(data.input(),values);
        return CalculationProjection.project(input,Calculations.evaluate(input,read.facts()),link,data.base(),data.asOf());
    }

    @Override public void execute(ResultRef ref,Command command,ReaderContext reader) {
        var data=revision(ref);
        if (!reader.write() || !command.baseRef().equals(data.base()) || command.expectedRev()!=ref.rev()
                || reader.device()==null || command.privacyEpoch()!=0) throw new IllegalArgumentException("invalid_command");
        var current=data.input();
        var input=switch (command.kind()) {
            case "apply" -> CalculationProjection.change(current,command.inputs());
            case "end" -> new CalcInput(current.method(),current.version(),current.operands(),List.of());
            default -> throw new IllegalArgumentException("unsupported_command");
        };
        var next=new Revision(data.base(),input,data.materials(),data.evidence(),data.parent(),data.asOf(),data.expires(),
                input.scenario().isEmpty()?"ended":"scenario");
        evaluate(ref,next,reader,0);
        var key=new ResultRef(ref.owner(),ref.conversationId(),ref.resultId(),Math.addExact(ref.rev(),1),null);
        revisions.add(key,next,next.expires());
    }
}
