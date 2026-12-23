package com.linkmind.finance.result;

import com.linkmind.Sha256;
import com.linkmind.conversation.result.*;
import com.linkmind.finance.data.evidence.EvidenceStore;
import com.linkmind.finance.data.source.Access.Purpose;
import com.linkmind.finance.input.PrivateInputs;
import com.linkmind.finance.input.PrivateInputs.Material;
import com.linkmind.finance.portfolio.Portfolio;
import com.linkmind.finance.portfolio.PortfolioScenario;
import com.linkmind.finance.portfolio.PortfolioScenario.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;

import static org.springframework.http.HttpStatus.*;

/** V owns the head, bindings, command ledger and commit transaction. H owns only the economic state. */
@Service
public final class PortfolioResults implements ResultProvider {
    static final String PROVIDER="portfolio";
    private static final String METHOD="portfolio/2";
    private static final Set<String> OUTPUT=Set.of("copy","print","export","speech");

    private record Revision(UUID conversation, UUID privacyRef, PortfolioBase base, PortfolioBase previous,
                            List<Shock> shocks, String status) {
        Revision { shocks=List.copyOf(shocks); }
        Instant expires() {
            var expiry=base.snapshot().expiresAt();
            return previous!=null && previous.snapshot().expiresAt().isBefore(expiry)
                    ?previous.snapshot().expiresAt():expiry;
        }
        @Override public String toString() { return "Revision[restricted]"; }
    }

    private record Key(String owner,UUID result,int rev) {}
    private record Reveal(Key key,String device,long privacyEpoch) {}
    private record RefreshKey(Key key,UUID command) {}
    private record Read(Revision revision,PortfolioScenario scenario,Portfolio.Market previous,
                        Portfolio.Market inspection,Access access) {}

    private final TemporaryResults<Key,Revision> temporary=new TemporaryResults<>();
    private final TemporaryResults<Reveal,Instant> reveals=new TemporaryResults<>();
    private final TemporaryResults<RefreshKey,PortfolioBase> refreshes=new TemporaryResults<>();
    private final TemporaryResults<Key,PortfolioBase> inspections=new TemporaryResults<>();
    private final PortfolioQuotes quotes;
    private final EvidenceStore evidence;
    private final PrivateInputs inputs;
    private final FinanceResult stored;
    private final ObjectMapper json;

    public PortfolioResults(PrivateInputs inputs,FinanceResult stored,ObjectMapper json,EvidenceStore evidence,PortfolioQuotes quotes) {
        this.quotes=quotes;
        this.evidence=evidence;
        this.inputs=inputs;
        this.stored=stored;
        this.json=json;
    }

    public String name() { return PROVIDER; }

    @Scheduled(fixedDelay=60000)
    public void expire() {
        temporary.expire();
        reveals.expire();
        refreshes.expire();
        inspections.expire();
    }

    private static Key key(ResultRef ref) { return new Key(ref.owner(),ref.resultId(),ref.rev()); }

    private static void check(boolean ok) {
        if (!ok) throw new ResponseStatusException(NOT_FOUND);
    }

    private static ResultRef next(ResultRef ref) {
        return new ResultRef(ref.owner(),ref.conversationId(),ref.resultId(),Math.addExact(ref.rev(),1),ref.privacyRef());
    }

    private Revision find(Key key) {
        var data=temporary.get(key);
        if (data!=null) return data;
        return stored.read(key.owner(),key.result(),key.rev(),name()).filter(v->METHOD.equals(v.calcVersion()))
                .map(v->json.readValue(v.payload(),Revision.class)).orElse(null);
    }

    Optional<ResultRef> resolve(String owner,UUID conversation,ResultLink link) {
        var data=find(new Key(owner,link.resultId(),link.rev()));
        if (data==null || !conversation.equals(data.conversation())) return Optional.empty();
        return Optional.of(new ResultRef(owner,conversation,link.resultId(),link.rev(),data.privacyRef()));
    }

    void checkOrigin(ResultRef ref,UUID messageId) {
        var version=find(key(ref));
        check(version!=null && ref.conversationId().equals(version.conversation()));
        var refs=new LinkedHashSet<>(version.base().inputs());
        if (version.previous()!=null) refs.addAll(version.previous().inputs());
        for (var id:refs) inputs.checkOrigin(ref.owner(),ref.conversationId(),id,messageId);
    }

    private Material input(ResultRef ref,String device,UUID id,String purpose) {
        return inputs.read(ref.owner(),ref.conversationId(),id,device,purpose);
    }

    private PortfolioBase.Read open(ResultRef ref,PortfolioBase base,List<Shock> shocks,
                                    java.util.function.Function<UUID,Material> resolve,Purpose purpose) {
        var snapshot=base.observations();
        var current=snapshot==null?null:quotes.replay(ref.owner(),snapshot,purpose)
                .orElseThrow(()->new ResponseStatusException(NOT_FOUND));
        return base.read(resolve,shocks,current);
    }

    private Read read(ResultRef ref,ReaderContext reader) {
        check(reader.destinationRef()==null && (OUTPUT.contains(reader.purpose()) || Set.of("display","preview",
                "evidence","hide","reveal","apply","end","refresh").contains(reader.purpose())));
        var version=find(key(ref));
        check(version!=null && ref.conversationId().equals(version.conversation())
                && version.privacyRef().equals(ref.privacyRef()) && version.expires().isAfter(Instant.now()));
        if (reader.write()) {
            var grants=new HashSet<>(version.base().snapshot().rightsRef());
            if (version.previous()!=null) grants.addAll(version.previous().snapshot().rightsRef());
            inputs.lockForResult(ref.owner(),ref.conversationId(),grants);
        }
        boolean output=OUTPUT.contains(reader.purpose());
        String purpose=output?"export":"display";
        var loaded=new HashMap<UUID,Material>();
        java.util.function.Function<UUID,Material> resolve=id->loaded.computeIfAbsent(id,
                k->input(ref,reader.device(),k,purpose));
        var base=version.base();
        var use=output?Purpose.EXPORT:Purpose.DISPLAY;
        var state=open(ref,base,version.shocks(),resolve,use);
        if (state.persistent()) check(evidence.snapshot(ref.owner(),base.snapshot().id(),use,"OWNER_WEB")
                .filter(base.snapshot()::equals).isPresent());
        Portfolio.Market previous=null;
        if (version.previous()!=null)
            previous=open(ref,version.previous(),List.of(),resolve,use).scenario().base();
        var reveal=reader.device()!=null && Set.of("display","preview").contains(reader.purpose())
                ?reveals.get(new Reveal(key(ref),reader.device(),state.privacyEpoch())):null;
        var expiry=version.expires();
        if (reveal!=null && reveal.isBefore(expiry)) expiry=reveal;
        var epoch=version.privacyRef()+"/"+base.snapshot().id();
        Portfolio.Market comparison=null;
        var inspected=inspections.get(key(ref));
        if (inspected!=null && ("display".equals(reader.purpose()) || output)) {
            try {
                comparison=open(ref,inspected,List.of(),resolve,use).scenario().base();
                epoch+="/"+inspected.snapshot().id();
                if (inspected.snapshot().expiresAt().isBefore(expiry)) expiry=inspected.snapshot().expiresAt();
            } catch (ResponseStatusException | IllegalArgumentException withdrawn) {
                // The optional comparison can expire independently. It never supplies the scenario's base.
            }
        }
        var access=new Access(base.snapshot().id(),version.status(),state.privacyEpoch(),Sha256.hex(epoch),
                expiry.atOffset(ZoneOffset.UTC),reveal==null);
        return new Read(version,state.scenario(),previous,comparison,access);
    }

    @Override public Optional<Access> access(ResultRef ref,ReaderContext reader) {
        try { return Optional.of(read(ref,reader).access()); }
        catch (ResponseStatusException | IllegalArgumentException denied) { return Optional.empty(); }
    }

    @Override public Projection project(ResultRef ref,ReaderContext reader,ResultLink link) {
        var state=read(ref,reader);
        boolean output=OUTPUT.contains(reader.purpose());
        var view=PortfolioProjection.project(state.scenario(),state.previous(),link,state.access().baseRef(),
                state.access().hidden(),output);
        return link.active() && state.inspection()!=null
                ?PortfolioProjection.inspected(view,state.scenario(),state.inspection()):view;
    }

    @Override public Optional<Projection.Detail> evidence(ResultRef ref,ReaderContext reader,String item) {
        if (!"basis".equals(item)) return Optional.empty();
        return Optional.of(new Projection.Detail(item,PortfolioProjection.basis(read(ref,reader).scenario())));
    }

    @Override public Projection preview(ResultRef ref,Map<String,String> changes,ReaderContext reader,ResultLink link) {
        var state=read(ref,reader);
        var scenario=PortfolioProjection.apply(state.scenario(),changes);
        return PortfolioProjection.project(scenario,null,link,state.access().baseRef(),state.access().hidden(),false);
    }

    private void append(ResultRef ref,Revision data) {
        inputs.lockForResult(ref.owner(),ref.conversationId(),data.base().snapshot().rightsRef());
        var dependencies=new HashMap<UUID,Material>();
        java.util.function.Function<UUID,Material> resolve=id->dependencies.computeIfAbsent(id,
                k->input(ref,null,k,"calculate"));
        open(ref,data.base(),data.shocks(),resolve,Purpose.CALCULATE);
        if (data.previous()!=null) open(ref,data.previous(),List.of(),resolve,Purpose.CALCULATE);
        if (dependencies.values().stream().allMatch(Material::saved)) {
            var snapshot=data.base().snapshot();
            if (ref.rev()==1 || data.previous()!=null) evidence.freeze(ref.owner(),snapshot);
            else check(evidence.snapshot(ref.owner(),snapshot.id(),Purpose.CALCULATE,"OWNER_WEB")
                    .filter(snapshot::equals).isPresent());
            stored.append(new FinanceResult.Revision(ref.owner(),ref.resultId(),ref.rev(),name(),
                    data.base().snapshot().id(),METHOD,json.writeValueAsString(data),data.expires().atOffset(ZoneOffset.UTC)));
        } else temporary.add(key(ref),data,data.expires());
    }

    /** The immutable input ids, never their contents, are captured for V's STOP check. */
    Runnable opening(ResultRef ref,List<Material> materials) {
        var data=new Revision(ref.conversationId(),ref.privacyRef(),PortfolioBase.freeze(materials),null,List.of(),"base");
        var initial=data.base().read(id->input(ref,null,id,"calculate"),List.of());
        initial.scenario().value();
        return ()->append(ref,data);
    }

    Map<String,String> changes(ResultRef ref,Map<String,String> inputs,String mode) {
        var state=read(ref,new ReaderContext("apply",null,null,false)).scenario();
        var result=new LinkedHashMap<>(inputs);
        var after=PortfolioProjection.apply(state,inputs);
        switch (mode) {
            case "replace" -> { return Map.copyOf(result); }
            case "only" -> state.shocks().forEach(s->result.putIfAbsent(s.factor()+"_"+s.targetRef(),"0"));
            case "compound" -> {
                var changes=after.shocks().stream().filter(s->inputs.containsKey(s.factor()+"_"+s.targetRef())).toList();
                if (changes.size()!=inputs.size()) throw new IllegalArgumentException("zero_increment");
                result.replaceAll((id,value)->"0");
                for (var shock:state.apply(changes,true,true).shocks()) {
                    String id=shock.factor()+"_"+shock.targetRef();
                    if (result.containsKey(id)) result.put(id,shock.value().toPlainString());
                }
            }
            default -> throw new IllegalArgumentException("invalid_mode");
        }
        PortfolioProjection.apply(state,result);
        return Map.copyOf(result);
    }

    private static Policy policy(PortfolioScenario current,Map<String,String> values) {
        if (current.shocks().isEmpty() && values.isEmpty()) return Policy.end;
        if (!values.keySet().equals(Set.of("scenarioPolicy"))) throw new ResponseStatusException(CONFLICT);
        return Policy.valueOf(values.get("scenarioPolicy"));
    }

    private List<Material> carry(ResultRef ref,Revision version,String device) {
        var base=version.base();
        if (inputs.newerPortfolio(ref.owner(),ref.conversationId(),base.snapshot().portfolioVersion(),device))
            throw new ResponseStatusException(CONFLICT,"PORTFOLIO_VERSION_CHANGED");
        var materials=new ArrayList<Material>();
        for (var id:base.inputs()) {
            var m=input(ref,device,id,"calculate");
            if (m.portfolio()!=null || "action".equals(m.kind())) materials.add(m);
        }
        return materials;
    }

    /** Local snapshot replacement needs a fresh explicit import. Never fall back to a previous vendor tick. */
    void imported(ResultRef ref,Command command,List<Material> imported) {
        var current=read(ref,new ReaderContext("refresh",null,null,false));
        var policy=policy(current.scenario(),command.inputs());
        var materials=carry(ref,current.revision(),null);
        if (imported.stream().anyMatch(m->m.portfolio()!=null)) throw new ResponseStatusException(CONFLICT);
        materials.addAll(imported);
        var replacement=PortfolioBase.freeze(materials);
        var next=replacement.read(id->input(ref,null,id,"calculate"),List.of()).scenario();
        current.scenario().refresh(next.portfolio(),next.base(),policy,false);
        refreshes.add(new RefreshKey(key(ref),command.commandId()),replacement,Instant.now().plusSeconds(300));
    }

    private static UUID operation(ResultRef ref,Command command) {
        var source=ref.resultId()+"/"+ref.rev()+"/"+command.baseRef()+"/"+command.privacyEpoch()
                +"/"+command.commandId()+"/"+command.inputs().getOrDefault("scenarioPolicy","");
        return UUID.nameUUIDFromBytes(source.getBytes(StandardCharsets.UTF_8));
    }

    /** Do not disclose custody identifiers to any remote endpoint. A retained basket also requires
     * a saved portfolio. A memory-only session may still provide new local quotes explicitly. */
    private PortfolioBase observations(ResultRef ref,Command command,ReaderContext reader,Read state,boolean collect) {
        var scenario=state.scenario();
        policy(scenario,command.inputs());
        var materials=carry(ref,state.revision(),reader.device());
        if (!materials.stream().allMatch(Material::saved)) throw new ResponseStatusException(UNPROCESSABLE_CONTENT);
        var id=operation(ref,command);
        var receipt=collect?quotes.refresh(ref.owner(),id,scenario):quotes.confirmed(ref.owner(),id,scenario);
        return PortfolioBase.freeze(materials,receipt.orElseThrow(() ->
                new ResponseStatusException(UNPROCESSABLE_CONTENT,"realtime_permission_required")).snapshot());
    }

    @Override public void refresh(ResultRef ref,Command command,ReaderContext reader) {
        // V already committed the registration. This collection phase holds no transaction locks.
        var outside=new ReaderContext(reader.purpose(),reader.destinationRef(),reader.device(),false);
        observations(ref,command,outside,read(ref,outside),true);
    }

    /** The receipt ID commits to the revision, old base, privacy generation and policy. Resolve only
     * the finite policy choices that were valid on this base. V also checks its original fingerprint. */
    @Override public Optional<Command> confirmedRefresh(ResultRef ref,UUID commandId,ReaderContext reader) {
        try {
            var state=read(ref,reader);
            var access=state.access();
            var policies=state.scenario().shocks().isEmpty()?List.of(""):List.of("keep","end","reapply");
            Command matched=null;
            for (var policy:policies) {
                var request=new Command(commandId,ref.rev(),access.baseRef(),access.privacyEpoch(),"refresh",
                        policy.isEmpty()?Map.of():Map.of("scenarioPolicy",policy));
                if (quotes.confirmed(ref.owner(),operation(ref,request),state.scenario()).isPresent()) {
                    if (matched!=null) return Optional.empty();
                    matched=request;
                }
            }
            if (matched!=null) carry(ref,state.revision(),reader.device());
            return Optional.ofNullable(matched);
        } catch (ResponseStatusException | IllegalArgumentException denied) { return Optional.empty(); }
    }

    @Override public void execute(ResultRef ref,Command command,ReaderContext reader) {
        check(reader.write());
        var state=read(ref,reader);
        var access=state.access();
        var data=state.revision();
        var base=data.base();
        var scenario=state.scenario();
        if (!"hide".equals(command.kind()) && (command.expectedRev()!=ref.rev()
                || !access.baseRef().equals(command.baseRef()) || access.privacyEpoch()!=command.privacyEpoch()))
            throw new ResponseStatusException(CONFLICT);
        switch (command.kind()) {
            case "hide" -> inputs.hide(ref.owner(),ref.conversationId(),base.snapshot().portfolioVersion(),reader.device());
            case "reveal" -> {
                check(reader.device()!=null && "reveal".equals(reader.purpose()));
                var grant=new Reveal(key(ref),reader.device(),access.privacyEpoch());
                var expiry=Instant.now().plusSeconds(60);
                reveals.replaceOnCommit(grant,expiry,expiry);
            }
            case "apply","end" -> {
                if ("end".equals(command.kind()) && scenario.shocks().isEmpty()) return;
                var after="end".equals(command.kind())?scenario.end():PortfolioProjection.apply(scenario,command.inputs());
                append(next(ref),new Revision(data.conversation(),ref.privacyRef(),base,null,after.shocks(),
                        after.shocks().isEmpty()?"ended":"scenario"));
            }
            case "refresh" -> {
                var key=new RefreshKey(key(ref),command.commandId());
                var replacement=refreshes.get(key);
                if (replacement==null) replacement=observations(ref,command,reader,state,false);
                else carry(ref,data,reader.device());
                inputs.lockForResult(ref.owner(),ref.conversationId(),replacement.snapshot().rightsRef());
                var next=open(ref,replacement,List.of(),id->input(ref,reader.device(),id,"calculate"),
                        Purpose.CALCULATE).scenario();
                var policy=policy(scenario,command.inputs());
                var refreshed=scenario.refresh(next.portfolio(),next.base(),policy,false);
                if (policy!=Policy.keep)
                    append(next(ref),new Revision(data.conversation(),ref.privacyRef(),replacement,base,
                            refreshed.head().shocks(),refreshed.head().shocks().isEmpty()?"base":"scenario"));
                else {
                    var expiry=Instant.now().plusSeconds(300);
                    inspections.replaceOnCommit(key(ref),replacement,expiry.isBefore(replacement.snapshot().expiresAt())
                            ?expiry:replacement.snapshot().expiresAt());
                }
            }
            default -> throw new ResponseStatusException(UNPROCESSABLE_CONTENT);
        }
    }
}
