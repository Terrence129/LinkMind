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
    private record Read(Revision revision,PortfolioScenario scenario,Portfolio.Market previous,Access access) {}

    private final TemporaryResults<Key,Revision> temporary=new TemporaryResults<>();
    private final TemporaryResults<Reveal,Boolean> reveals=new TemporaryResults<>();
    private final TemporaryResults<RefreshKey,PortfolioBase> refreshes=new TemporaryResults<>();
    private final EvidenceStore evidence;
    private final PrivateInputs inputs;
    private final FinanceResult stored;
    private final ObjectMapper json;

    public PortfolioResults(PrivateInputs inputs,FinanceResult stored,ObjectMapper json,EvidenceStore evidence) {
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

    private Read read(ResultRef ref,ReaderContext reader) {
        check(reader.destinationRef()==null && !"sharePreview".equals(reader.purpose()));
        var version=find(key(ref));
        check(version!=null && ref.conversationId().equals(version.conversation())
                && version.privacyRef().equals(ref.privacyRef()) && version.expires().isAfter(Instant.now()));
        boolean output=OUTPUT.contains(reader.purpose());
        String purpose=output?"export":"display";
        var loaded=new HashMap<UUID,Material>();
        java.util.function.Function<UUID,Material> resolve=id->loaded.computeIfAbsent(id,
                k->input(ref,reader.device(),k,purpose));
        var base=version.base();
        var state=base.read(resolve,version.shocks());
        Portfolio.Market previous=null;
        if (version.previous()!=null)
            previous=version.previous().read(resolve,List.of()).scenario().base();
        boolean hidden=output || reader.device()==null || !Set.of("display","preview").contains(reader.purpose())
                || reveals.get(new Reveal(key(ref),reader.device(),state.privacyEpoch()))==null;
        var access=new Access(base.snapshot().id(),version.status(),state.privacyEpoch(),
                Sha256.hex(version.privacyRef()+"/"+base.snapshot().id()),version.expires().atOffset(ZoneOffset.UTC),hidden);
        return new Read(version,state.scenario(),previous,access);
    }

    @Override public Optional<Access> access(ResultRef ref,ReaderContext reader) {
        try { return Optional.of(read(ref,reader).access()); }
        catch (ResponseStatusException | IllegalArgumentException denied) { return Optional.empty(); }
    }

    @Override public Projection project(ResultRef ref,ReaderContext reader,ResultLink link) {
        var state=read(ref,reader);
        return PortfolioProjection.project(state.scenario(),state.previous(),link,state.access().baseRef(),
                state.access().hidden(),OUTPUT.contains(reader.purpose()));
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
        var dependencies=new HashMap<UUID,Material>();
        java.util.function.Function<UUID,Material> resolve=id->dependencies.computeIfAbsent(id,
                k->input(ref,null,k,"calculate"));
        data.base().read(resolve,data.shocks());
        if (data.previous()!=null) data.previous().read(resolve,List.of());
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

    /** Local snapshot replacement needs a fresh explicit import. Never fall back to a previous vendor tick. */
    void imported(ResultRef ref,Command command,List<Material> imported) {
        var current=read(ref,new ReaderContext("refresh",null,null,false));
        var policy=policy(current.scenario(),command.inputs());
        var materials=new ArrayList<Material>();
        materials.add(input(ref,null,current.revision().base().snapshot().portfolioVersion(),"calculate"));
        if (imported.stream().anyMatch(m->m.portfolio()!=null)) throw new ResponseStatusException(CONFLICT);
        materials.addAll(imported);
        var replacement=PortfolioBase.freeze(materials);
        var next=replacement.read(id->input(ref,null,id,"calculate"),List.of()).scenario();
        current.scenario().refresh(next.portfolio(),next.base(),policy,false);
        refreshes.add(new RefreshKey(key(ref),command.commandId()),replacement,Instant.now().plusSeconds(300));
    }

    @Override public void refresh(ResultRef ref,Command command,ReaderContext reader) {
        var state=read(ref,reader);
        policy(state.scenario(),command.inputs());
        // An owner-local grant never includes permission to send the positions' identifiers to a vendor.
        throw new ResponseStatusException(UNPROCESSABLE_CONTENT,"realtime_permission_required");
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
                if (reveals.get(grant)==null) reveals.add(grant,true,Instant.now().plusSeconds(60));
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
                check(replacement!=null);
                var next=replacement.read(id->input(ref,reader.device(),id,"calculate"),List.of()).scenario();
                var policy=policy(scenario,command.inputs());
                var refreshed=scenario.refresh(next.portfolio(),next.base(),policy,false);
                if (policy!=Policy.keep)
                    append(next(ref),new Revision(data.conversation(),ref.privacyRef(),replacement,base,
                            refreshed.head().shocks(),refreshed.head().shocks().isEmpty()?"base":"scenario"));
                refreshes.remove(key);
            }
            default -> throw new ResponseStatusException(UNPROCESSABLE_CONTENT);
        }
    }
}
